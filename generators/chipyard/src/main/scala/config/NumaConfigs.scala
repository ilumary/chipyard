package chipyard

import chisel3._
import org.chipsalliance.cde.config.{Config, Parameters}
import freechips.rocketchip.subsystem.SBUS
import testchipip.soc.OBUS

// ---------------------------------------------------------------------------------------
// NUMA system from chips connected by serial-TL.
//
//   compute chip (NumaComputeChipConfig):
//     Rocket + L1s, local L2 + 256 MiB local DRAM at 0x8000_0000 (same as SimpleL2RocketConfig),
//     plus a coherent window 0x1_0000_0000 .. 0x1_0FFF_FFFF that lives on the memory chip.
//     withL2p = true:  the window goes through the L2p, a ProbableInclusiveCache between the sbus and
//                      the off-chip bus (WithCachedOffchipBusClient, numa/ProbableInclusiveCacheConfigs.scala)
//     withL2p = false: the L1s Acquire window lines directly over the link (the step-2 setup)
//   memory chip (NumaMemoryChipConfig):
//     no cores; one serial-TL client port per compute chip; InclusiveCache as L3;
//     4 GiB DRAM at 0x8000_0000, which contains the window.
//
//     chip 0: L1 ─ sbus ─┬─ L2 ─ cork ─ local DRAM
//                        └─ L2p ─ obus ─ serial-TL 1 ══╗
//                                                      ╠══ chip 2: serial-TL 0/1 ─ fbus ─ sbus ─ L3 ─ cork ─ DRAM
//                        ┌─ L2p ─ obus ─ serial-TL 1 ══╝
//     chip 1: L1 ─ sbus ─┴─ L2 ─ cork ─ local DRAM
//
// ---------------------------------------------------------------------------------------

object NumaParams {
  val windowBase = BigInt("100000000", 16)  // 0x1_0000_0000
  val windowSize = BigInt("10000000", 16)   // 256 MiB

  // Chip-to-chip link: 16 bits per link cycle at the chips' 500 MHz.
  // (Chipyard's default is 4 bits at 100 MHz, about 20x slower.) Same on both ends.
  def c2cPhy = testchipip.serdes.CreditedSourceSyncSerialPhyParams(phitWidth = 16, freqMHz = 500)

  // Chip-to-chip links as (chipA, portA, chipB, portB). Used both for the harness wiring
  // and by the logger, so the two can never disagree.
  val links: Seq[(Int, Int, Int, Int)] = Seq(
    (0, 1, 2, 0),   // chip 0 port 1 <-> chip 2 port 0
    (1, 1, 2, 1))   // chip 1 port 1 <-> chip 2 port 1

  // One compute chip (0) and the memory chip (1)
  val singleHostLinks: Seq[(Int, Int, Int, Int)] = Seq((0, 1, 1, 0))
}

class NumaComputeChipConfig(
  withL2p: Boolean = true,
  l2p: chipyard.numa.InclusiveCacheLevelParams = chipyard.numa.InclusiveCacheLevelParams(nWays = 4, capacityKB = 16)
) extends Config(
  new testchipip.soc.WithChipIdPin ++                                  // chip ID readable at 0x2000
  new chipyard.harness.WithSerialTLTiedOff(tieoffs = Some(Seq(1))) ++  // tie off port 1 if simulated alone
  new testchipip.serdes.WithSerialTL(Seq(
    testchipip.serdes.SerialTLParams(                                   // port 0: harness / fesvr, as in AbstractConfig
      client = Some(testchipip.serdes.SerialTLClientParams(totalIdBits = 4)),
      phyParams = testchipip.serdes.DecoupledExternalSyncSerialPhyParams(phitWidth = 32, flitWidth = 32),
      bundleParams = testchipip.serdes.TLSerdesser.STANDARD_TLBUNDLE_PARAMS.copy(sinkBits = 9)),
    testchipip.serdes.SerialTLParams( // port 1: to the memory chip
      manager = Some(testchipip.serdes.SerialTLManagerParams(
        cohParams = Seq(testchipip.serdes.ManagerCOHParams( // coherent: may be Acquired, sends probes
          address = NumaParams.windowBase,
          size    = NumaParams.windowSize)),
        slaveWhere = OBUS,
        isMemoryDevice = true)),
      phyParams = NumaParams.c2cPhy))) ++
  (if (withL2p) new chipyard.numa.WithCachedOffchipBusClient(SBUS, l2p) // sbus -> L2p -> obus
   else         new testchipip.soc.WithOffchipBusClient(SBUS)) ++        // sbus -> obus
  new testchipip.soc.WithOffchipBus ++
  new SimpleL2RocketConfig) // core, local L2, local DRAM

class NumaMemoryChipConfig(
  ports: Int = 2,        // one serial-TL port per compute chip
  l3Ways: Int = 8,
  l3KB: Int = 512        // L3 capacity; sets = l3KB * 1024 / (64 * l3Ways)
) extends Config(
  new chipyard.harness.WithSerialTLTiedOff ++ // no fesvr here; overridden by the chip-to-chip links
  new testchipip.serdes.WithSerialTL(Seq.fill(ports)( // port i: from a compute chip
    testchipip.serdes.SerialTLParams(
      client = Some(testchipip.serdes.SerialTLClientParams(supportsProbe = true)),
      phyParams = NumaParams.c2cPhy))) ++
  new freechips.rocketchip.subsystem.WithInclusiveCache(nWays = l3Ways, capacityKB = l3KB) ++ // L3, replaces NoCoresConfig's BroadcastHub
  new freechips.rocketchip.subsystem.WithNBanks(1) ++
  new freechips.rocketchip.subsystem.WithExtMemSize((1L << 30) * 4) ++ // 4 GiB at 0x8000_0000, contains the window
  new chipyard.NoCoresConfig)

// A whole system: chip i gets chips(i); links as in NumaParams; the simulation ends when all
// compute chips (the ones with fesvr) have exited.
class NumaSystem(chips: Seq[Parameters], links: Seq[(Int, Int, Int, Int)], computeChips: Seq[Int]) extends Config(
  new chipyard.harness.WithAbsoluteFreqHarnessClockInstantiator ++
  new chipyard.harness.WithCustomSuccessFn(cs => computeChips.map(i => cs(i)).reduce(_ && _)) ++
  links.map { case (a, pa, b, pb) =>
    new chipyard.harness.WithMultiChipSerialTL(chip0 = a, chip1 = b, chip0portId = pa, chip1portId = pb): Parameters
  }.reduce(_ ++ _) ++
  chips.zipWithIndex.map { case (c, i) => new chipyard.harness.WithMultiChip(i, c): Parameters }.reduce(_ ++ _))

// The machine-readable TileLink log (numa/TLMultiChipMessageLog.scala).
// Edge ids: c<chip>.L2 / .L2p / .cork / .dram / .link on compute chips, c<chip>.L3 / .cork / .dram
// on the memory chip.
object NumaLog {
  import chipyard.tllog.{TLMultiChipMessageLog, WithTLMultiChipMessageLog}
  def compute(links: Seq[(Int, Int, Int, Int)]) = new WithTLMultiChipMessageLog(links = links)
  def memory(links: Seq[(Int, Int, Int, Int)])  = new WithTLMultiChipMessageLog(
    names = TLMultiChipMessageLog.defaultNames + ("InclusiveCache" -> "L3"),
    links = links)
}

class NumaSystemConfig extends NumaSystem(
  Seq(new NumaComputeChipConfig, new NumaComputeChipConfig, new NumaMemoryChipConfig),
  NumaParams.links, computeChips = Seq(0, 1))

class TLLogNumaSystemConfig extends NumaSystem(
  Seq(NumaLog.compute(NumaParams.links) ++ new NumaComputeChipConfig,
      NumaLog.compute(NumaParams.links) ++ new NumaComputeChipConfig,
      NumaLog.memory(NumaParams.links)  ++ new NumaMemoryChipConfig),
  NumaParams.links, computeChips = Seq(0, 1))

class TLLogNumaDirectSystemConfig extends NumaSystem(
  Seq(NumaLog.compute(NumaParams.links) ++ new NumaComputeChipConfig(withL2p = false),
      NumaLog.compute(NumaParams.links) ++ new NumaComputeChipConfig(withL2p = false),
      NumaLog.memory(NumaParams.links)  ++ new NumaMemoryChipConfig),
  NumaParams.links, computeChips = Seq(0, 1))

// one compute chip (with L2p) and a memory chip whose L3 has only 16 lines
// (2 ways x 8 sets), so it keeps taking lines back from the L2p.
class TLLogNumaSingleHostConfig extends NumaSystem(
  Seq(NumaLog.compute(NumaParams.singleHostLinks) ++ new NumaComputeChipConfig,
      NumaLog.memory(NumaParams.singleHostLinks)  ++ new NumaMemoryChipConfig(ports = 1, l3Ways = 2, l3KB = 1)),
  NumaParams.singleHostLinks, computeChips = Seq(0))