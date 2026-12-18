package chipyard.numa

import chisel3._
import org.chipsalliance.cde.config.{Config, Parameters}
import org.chipsalliance.diplomacy.lazymodule.{LazyModule, LazyModuleImp, LazyScope}
import org.chipsalliance.diplomacy.nodes.NodeHandle
import freechips.rocketchip.diplomacy.IdRange
import freechips.rocketchip.prci.NoCrossing
import freechips.rocketchip.subsystem.{CBUS, InSubsystem, SBUS, SubsystemBankedCoherenceKey, SystemBusKey,
  TLBusWrapperLocation, TLNetworkTopologyLocated}
import freechips.rocketchip.tilelink.{TLBuffer, TLBusWrapper, TLBusWrapperConnection, TLBusWrapperTopology,
  TLCacheCork, TLClientNode, TLClientParameters, TLFilter, TLFragmenter, TLMasterParameters,
  TLMasterPortParameters, TLXbar}
import testchipip.soc.OBUS
import sifive.blocks.inclusivecache

// =============================================================================================
// Config fragments that use ProbableInclusiveCache (numa/probable), the copy of the normal
// InclusiveCache that can also be probed from below.
//
//   WithTwoLevelInclusiveCache   two cache levels where the normal L2 goes:
//                                  sbus ─ ProbableInclusiveCache ─ InclusiveCache ─ cork ─ mbus
//   WithCachedOffchipBusClient   the sbus -> obus connection with a ProbableInclusiveCache in it:
//                                  sbus ─ ProbableInclusiveCache ─ obus ─ (serial-TL port, ...)
//
// Both take the size of each cache as an InclusiveCacheLevelParams, with the same names and
// meaning as the parameters of the normal WithInclusiveCache.
// =============================================================================================

/** Size, timing and control registers of one cache level, as in WithInclusiveCache.
  *
  * @param nWays              associativity (at least 2)
  * @param capacityKB         capacity; sets = capacityKB * 1024 / (64 * nWays * banks) must be a power of two
  * @param outerLatencyCycles round trip to the next level, in cycles; sizes the number of MSHRs
  * @param subBankingFactor   data-array sub-banking, as in WithInclusiveCache
  * @param writeBytes         write granularity of the data array
  * @param ctrlAddr           base address of the 4 KiB block of control registers (flush) on the
  *                           control bus, or None. The normal L2 uses 0x2010000.
  */
case class InclusiveCacheLevelParams(
  nWays: Int = 8,
  capacityKB: Int = 512,
  outerLatencyCycles: Int = 40,
  subBankingFactor: Int = 4,
  writeBytes: Int = 8,
  ctrlAddr: Option[BigInt] = None
) {
  def sets(blockBytes: Int, banks: Int): Int = (capacityKB * 1024) / (blockBytes * nWays * banks)
}

object InclusiveCacheLevels {
  // The two caches have their own copies of the parameter classes (same fields, different packages)

  def probable(level: Int, c: InclusiveCacheLevelParams, blockBytes: Int, beatBytes: Int, banks: Int,
               ctrlBeatBytes: Int)(implicit p: Parameters): chipyard.numa.probable.ProbableInclusiveCache = {
    import chipyard.numa.probable._
    LazyModule(new ProbableInclusiveCache(
      CacheParameters(level = level, ways = c.nWays, sets = c.sets(blockBytes, banks),
        blockBytes = blockBytes, beatBytes = beatBytes, hintsSkipProbe = false),
      InclusiveCacheMicroParameters(writeBytes = c.writeBytes, memCycles = c.outerLatencyCycles,
        portFactor = c.subBankingFactor),
      c.ctrlAddr.map(a => InclusiveCacheControlParameters(address = a, beatBytes = ctrlBeatBytes, bankedControl = false))))
  }

  def normal(level: Int, c: InclusiveCacheLevelParams, blockBytes: Int, beatBytes: Int, banks: Int,
             ctrlBeatBytes: Int)(implicit p: Parameters): inclusivecache.InclusiveCache = {
    import inclusivecache._
    LazyModule(new InclusiveCache(
      CacheParameters(level = level, ways = c.nWays, sets = c.sets(blockBytes, banks),
        blockBytes = blockBytes, beatBytes = beatBytes, hintsSkipProbe = false),
      InclusiveCacheMicroParameters(writeBytes = c.writeBytes, memCycles = c.outerLatencyCycles,
        portFactor = c.subBankingFactor),
      c.ctrlAddr.map(a => InclusiveCacheControlParameters(address = a, beatBytes = ctrlBeatBytes, bankedControl = false))))
  }

  // Control registers hang off the control bus, single beats only (as for the normal L2)
  def ctrlPort(cbus: TLBusWrapper, name: String)(implicit p: Parameters) =
    LazyScope(s"${name}_ctrl_xing", s"TL${name}CtrlCrossing") {
      TLBuffer(1) := TLFragmenter(cbus, Some(s"${name}Ctrl")) := cbus.crossOutHelper(NoCrossing)
    }

  // The dcache's uncached (MMIO) requests never go to memory, so a cache in front of memory
  // need not know that client (same filter as in WithInclusiveCache)
  def skipMMIO(x: TLClientParameters): Option[TLClientParameters] = {
    val dcacheMMIO =
      x.requestFifo &&
      x.sourceId.start % 2 == 1 && // 1 => dcache issues acquires from another master
      x.nodePath.last.name == "dcache.node"
    if (dcacheMMIO) None else Some(x)
  }
}

/** Two cache levels in the place of the normal L2 (Rocket Chip's coherence manager, between the
  * system bus and the memory bus):
  *
  *   L1s ─ sbus ─ inner: ProbableInclusiveCache ─ outer: InclusiveCache ─ cork ─ mbus ─ DRAM
  *
  * The outer level is inclusive: when it needs room, it probes the inner level (back-invalidation),
  * which probes the L1s. The inner level must therefore be the probe-able copy; the outer one is the
  * normal cache, since nothing probes it from below. Use instead of WithInclusiveCache.
  *
  * With banks (WithNBanks), each bank gets its own pair; capacities are totals, as in WithInclusiveCache.
  */
class WithTwoLevelInclusiveCache(
  inner: InclusiveCacheLevelParams = InclusiveCacheLevelParams(nWays = 8, capacityKB = 512),
  outer: InclusiveCacheLevelParams = InclusiveCacheLevelParams(nWays = 8, capacityKB = 2048)
) extends Config((site, here, up) => {
  case SubsystemBankedCoherenceKey => up(SubsystemBankedCoherenceKey, site).copy(coherenceManager = { context =>
    implicit val p: Parameters = context.p
    val sbus  = context.tlBusWrapperLocationMap(SBUS)
    val cbus  = context.tlBusWrapperLocationMap.lift(CBUS).getOrElse(sbus)
    val banks = p(SubsystemBankedCoherenceKey).nBanks

    val l2 = InclusiveCacheLevels.probable(2, inner, sbus.blockBytes, sbus.beatBytes, banks, cbus.beatBytes)
    val l3 = InclusiveCacheLevels.normal(3, outer, sbus.blockBytes, sbus.beatBytes, banks, cbus.beatBytes)
    l2.suggestName("l2")
    l3.suggestName("l3")

    val filter = LazyModule(new TLFilter(cfilter = InclusiveCacheLevels.skipMMIO))
    val cork   = LazyModule(new TLCacheCork) // the outer level's Acquire/Release -> Get/Put for the memory bus
    l2.node   :*= filter.node
    l3.node   :*= l2.node
    cork.node :*= l3.node

    l2.ctrls.foreach(_.ctrlnode := InclusiveCacheLevels.ctrlPort(cbus, "L2"))
    l3.ctrls.foreach(_.ctrlnode := InclusiveCacheLevels.ctrlPort(cbus, "L3"))
    (filter.node, cork.node, None)
  })
})

/** The connection from a bus (default: the system bus) to the off-chip bus, with a
  * ProbableInclusiveCache in it:
  *
  *   sbus ─ ProbableInclusiveCache ─ obus ─ whatever is attached to the obus (e.g. a serial-TL port)
  *
  * A drop-in replacement for testchipip's WithOffchipBusClient(location): everything that goes
  * off-chip through the obus now passes this cache. If the far side is coherent (it can be Acquired
  * from and sends probes, like a serial-TL port with cohParams), the cache Acquires lines from it and
  * answers its probes, probing the L1s when needed.
  *
  * The cache is built inside the bus connection (Rocket Chip lets a connection "inject" nodes, which
  * testchipip uses for an address filter). It runs on the bus's clock, and the obus still gets its
  * clock from that bus. A connection only sees the two buses, not the control bus, so this cache
  * cannot have control registers.
  */
class WithCachedOffchipBusClient(
  location: TLBusWrapperLocation = SBUS,
  cache: InclusiveCacheLevelParams = InclusiveCacheLevelParams(nWays = 4, capacityKB = 16)
) extends Config((site, here, up) => {
  case TLNetworkTopologyLocated(InSubsystem) => up(TLNetworkTopologyLocated(InSubsystem)) :+
    CachedOffchipBusTopologyConnectionParams(location, cache)
})

case class CachedOffchipBusTopologyConnectionParams(location: TLBusWrapperLocation, cache: InclusiveCacheLevelParams)
  extends TLBusWrapperTopology(
    instantiations = Nil,
    connections = List((location, OBUS, TLBusWrapperConnection(driveClockFromMaster = Some(true))(
      inject = (q: Parameters) => {
        implicit val p: Parameters = q
        require(cache.ctrlAddr.isEmpty, "WithCachedOffchipBusClient: this cache cannot have control registers")
        val bus = p(SystemBusKey) // the cache is on the system-bus side of the connection
        val c = InclusiveCacheLevels.probable(2, cache, bus.blockBytes, bus.beatBytes, banks = 1, ctrlBeatBytes = bus.beatBytes)
        c.suggestName("offchip_cache")

        // Workaround: testchipip's serial-TL port (its TLSourceCombiner) expects at least one
        // non-caching client behind it and fails to elaborate without one ("empty.reduceLeft" in
        // SourceCombiner.scala). With this cache in front, the cache is the only client. So add a
        // non-caching client that never sends anything. (The real fix is one line in testchipip:
        // foldLeft(false.B)(_ || _) instead of reduce(_ || _).)
        val idle = LazyModule(new TLIdleClient("offchip_idle_client"))
        val xbar = LazyModule(new TLXbar)
        xbar.node := c.node
        xbar.node := idle.node
        NodeHandle(c.node, xbar.node) // in: the cache (from the bus); out: the xbar (to the obus)
      }))))

/** A TileLink client that never sends a request. See the workaround in WithCachedOffchipBusClient. */
class TLIdleClient(name: String)(implicit p: Parameters) extends LazyModule {
  val node = TLClientNode(Seq(TLMasterPortParameters.v1(Seq(
    TLMasterParameters.v1(name = name, sourceId = IdRange(0, 1))))))

  lazy val module = new Impl
  class Impl extends LazyModuleImp(this) {
    node.out.foreach { case (out, _) =>
      out.a.valid := false.B
      out.a.bits  := DontCare
      out.d.ready := true.B
    }
  }
}