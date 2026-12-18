package chipyard.numa

import chisel3._
import chisel3.util._

import org.chipsalliance.cde.config.{Config, Parameters}
import org.chipsalliance.diplomacy.lazymodule._
import freechips.rocketchip.diplomacy.{AddressSet, IdRange, TransferSizes}
import freechips.rocketchip.subsystem.BaseSubsystemConfig
import freechips.rocketchip.tilelink._
import freechips.rocketchip.unittest._

import chipyard.numa.probable.{CacheParameters, InclusiveCacheMicroParameters, ProbableInclusiveCache}
import sifive.blocks.inclusivecache.{
  InclusiveCache => StockInclusiveCache,
  CacheParameters => StockCacheParameters,
  InclusiveCacheMicroParameters => StockMicroParameters}

// ---------------------------------------------------------------------------------------------
// Unit test for ProbableInclusiveCache. No cores, no chips: two probe-able caches share
// one memory with random traffic.
//
//   fuzzer 0 -> model 0 -> (L1) -> L2p 0 -+
//                                         +-> xbar -> shared manager -> RAM
//   fuzzer 1 -> model 1 -> (L1) -> L2p 1 -+
//
// Shared manager:
//   ViaBroadcast  TLBroadcast: probes every other cache on each request
//   ViaL3         a tiny stock InclusiveCache (+ cork): probes only the caches its directory names,
//                 and back-invalidates when it runs out of room. Close to memory chip in numa config
//
// The optional L1 is another ProbableInclusiveCache. With it, the newest data may be one
// level further up, so an L2p must probe its L1 before it can answer.
//
// Based on CXLHomeTest.scala from julianpritzi/chipyard@e609c2a (cxl-two-hosts).
//
// Run (sims/verilator):
//   make run-binary-fast SUB_PROJECT=rocketchip CONFIG_PACKAGE=chipyard.numa CONFIG=ProbableCacheUnitTestConfig BINARY=none
// ---------------------------------------------------------------------------------------------

sealed trait SharedManager { def label: String }
case object ViaBroadcast extends SharedManager { val label = "broadcast" }
case class ViaL3(ways: Int, sets: Int) extends SharedManager { val label = s"L3(${ways}x$sets)" }

class ProbablePair(txns: Int, withL1: Boolean, shared: SharedManager)(implicit p: Parameters) extends LazyModule {
  val blockBytes = 64
  val beatBytes  = 8
  val window     = AddressSet(0x0, 0x3ff) // 16 lines: few, so that the two sides collide a lot

  val xbar  = LazyModule(new TLXbar)
  val ram   = LazyModule(new TLRAM(window, beatBytes = beatBytes))
  val watch = TLIdentityNode() // no hardware

  shared match {
    case ViaBroadcast =>
      val broadcast = LazyModule(new TLBroadcast(blockBytes))
      ram.node := TLFragmenter(beatBytes, blockBytes) := TLNoMinLatency() := broadcast.node := watch := xbar.node
    case ViaL3(ways, sets) =>
      val l3 = LazyModule(new StockInclusiveCache(
        StockCacheParameters(level = 3, ways = ways, sets = sets, blockBytes = blockBytes,
                             beatBytes = beatBytes, hintsSkipProbe = false),
        StockMicroParameters(writeBytes = 8)))
      val cork = LazyModule(new TLCacheCork) // the L3's Acquire/Release -> Get/Put for the RAM
      ram.node := TLFragmenter(beatBytes, blockBytes) := cork.node := l3.node := watch := xbar.node
  }

  val fuzzers = Seq.tabulate(2) { i =>
    // 8 lines: half of the window, so there are also normal evictions
    val l2p = LazyModule(new ProbableInclusiveCache(
      CacheParameters(level = 2, ways = 2, sets = 4, blockBytes, beatBytes, hintsSkipProbe = false),
      InclusiveCacheMicroParameters(writeBytes = 8)))

    val words = AddressSet(window.base + i * 8, window.mask & ~BigInt(8)) // even or odd 8-byte words
    val fuzz  = LazyModule(new TLFuzzer(txns, overrideAddress = Some(words)))
    val model = LazyModule(new TLRAMModel(s"ProbablePair$i"))

    // Reads may cover a whole line, writes only one word
    val word = TransferSizes(1, 8)
    val smallWrites = TLFilter(mfilter = m => Some(m.v1copy(
      supportsPutFull    = m.supportsPutFull.intersect(word),
      supportsPutPartial = m.supportsPutPartial.intersect(word),
      supportsArithmetic = m.supportsArithmetic.intersect(word),
      supportsLogical    = m.supportsLogical.intersect(word))))

    shared match {
      case ViaBroadcast => xbar.node := TLReleaseIds() := TLDelayer(0.1) := l2p.node
      case _            => xbar.node := TLDelayer(0.1) := l2p.node
    }

    if (withL1) {
      val l1 = LazyModule(new ProbableInclusiveCache(
        CacheParameters(level = 1, ways = 2, sets = 2, blockBytes, beatBytes, hintsSkipProbe = false),
        InclusiveCacheMicroParameters(writeBytes = 8)))
      l2p.node := TLDelayer(0.1) := l1.node := smallWrites := model.node := fuzz.node
    } else {
      l2p.node := smallWrites := model.node := fuzz.node
    }
    fuzz
  }

  lazy val module = new Impl
  class Impl extends LazyModuleImp(this) with UnitTestModule {
    io.finished := fuzzers.map(_.module.io.finished).reduce(_ && _)

    // So that a pass also shows that lines really moved between the caches
    val (wires, edge) = watch.in.head
    val probes  = RegInit(0.U(32.W))
    val answers = RegInit(0.U(32.W))
    val isAnswer = wires.c.bits.opcode === TLMessages.ProbeAck || wires.c.bits.opcode === TLMessages.ProbeAckData
    val (_, cLast, _) = edge.firstlast(wires.c)
    when (wires.b.fire) { probes := probes + 1.U }
    when (wires.c.fire && cLast && isAnswer) { answers := answers + 1.U }

    val cycle = RegInit(0.U(32.W))
    cycle := cycle + 1.U
    when (cycle(12, 0) === 0.U || (io.finished && !RegNext(io.finished, false.B))) {
      printf(s"[ProbablePair shared=${shared.label} withL1=$withL1] " +
             "cycle %d: finished=%d probes=%d answers=%d\n", cycle, io.finished, probes, answers)
    }
  }
}

class ProbablePairTest(txns: Int, withL1: Boolean, shared: SharedManager, timeout: Int)(implicit p: Parameters)
    extends UnitTest(timeout) {
  val dut = Module(LazyModule(new ProbablePair(txns, withL1, shared)).module)
  io.finished := dut.io.finished
  dut.io.start := io.start
}

// Four tests: {TLBroadcast, tiny L3} x {without, with L1}
class WithProbableCacheUnitTests(txns: Int = 5000, timeout: Int = 500000) extends Config((site, here, up) => {
  case UnitTests => (q: Parameters) => {
    implicit val p = q
    for {
      shared <- Seq[SharedManager](ViaBroadcast, ViaL3(ways = 2, sets = 2)) // L3: 4 lines, smaller than one L2p
      withL1 <- Seq(false, true)
    } yield Module(new ProbablePairTest(txns, withL1, shared, timeout))
  }
})

class ProbableCacheUnitTestConfig extends Config(new WithProbableCacheUnitTests ++ new BaseSubsystemConfig)

// ---------------------------------------------------------------------------------------------
// Two small adapters for TLBroadcast, from julianpritzi/chipyard@e609c2a (CXLSharedMem.scala).
// ---------------------------------------------------------------------------------------------

/** Gives write-backs (Release) their own IDs. A cache may use one ID for an Acquire and a Release at
  * the same time. That is legal (A and C have separate ID spaces), but TLBroadcast can turn both into
  * requests with the same ID.
  */
class TLReleaseIds(implicit p: Parameters) extends LazyModule {
  def offset(ids: Int) = 1 << log2Ceil(ids) // one extra ID bit, set for a Release
  val node = TLAdapterNode(clientFn = { cp =>
    require (cp.clients.size == 1, s"TLReleaseIds expects one client (a cache), got ${cp.clients.map(_.name)}")
    cp.v1copy(clients = cp.clients.map(c => c.v1copy(sourceId = IdRange(0, 2 * offset(cp.endSourceId)))))
  })

  lazy val module = new Impl
  class Impl extends LazyModuleImp(this) {
    (node.in zip node.out).foreach { case ((in, edgeIn), (out, _)) =>
      out <> in
      val isRelease = in.c.bits.opcode === TLMessages.Release || in.c.bits.opcode === TLMessages.ReleaseData
      out.c.bits.source := in.c.bits.source | Mux(isRelease, offset(edgeIn.client.endSourceId).U, 0.U)
      in.d.bits.source  := out.d.bits.source // narrower: drops the extra bit again
    }
  }
}

object TLReleaseIds {
  def apply()(implicit p: Parameters): TLNode = LazyModule(new TLReleaseIds).node
}

/** TLBroadcast passes on the RAM's "answers take at least 1 cycle", but acknowledges a Release in the
  * same cycle. This promises 0 cycles instead, so the protocol checkers don't complain.
  */
class TLNoMinLatency(implicit p: Parameters) extends LazyModule {
  val node = TLAdapterNode(managerFn = _.v1copy(minLatency = 0))
  lazy val module = new Impl
  class Impl extends LazyModuleImp(this) {
    (node.in zip node.out).foreach { case ((in, _), (out, _)) => out <> in }
  }
}

object TLNoMinLatency {
  def apply()(implicit p: Parameters): TLNode = LazyModule(new TLNoMinLatency).node
}