package chipyard

import chisel3._
import org.chipsalliance.cde.config.{Config, Parameters}
import freechips.rocketchip.subsystem.SBUS
import testchipip.soc.OBUS

// ---------------------------------------------------------------------------------------
// A NUMA system from three chips, without new hardware.
//
//   chip 0, chip 1 (NumaComputeChipConfig):
//     Rocket + L1s, local L2 + 256 MiB local DRAM at 0x8000_0000 (same as SimpleL2RocketConfig),
//     plus a coherent window 0x1_0000_0000 .. 0x1_0FFF_FFFF that lives on chip 2.
//     The L1s Acquire window lines directly over serial-TL port 1 (no L2 on that path yet).
//   chip 2 (NumaMemoryChipConfig):
//     no cores; one serial-TL client port per compute chip; InclusiveCache as L3;
//     4 GiB DRAM at 0x8000_0000, which contains the window.
//
//     chip 0: L1 ─ sbus ─┬─ L2 ─ cork ─ local DRAM
//                        └─ obus ─ serial-TL 1 ══╗
//                                                ╠══ chip 2: serial-TL 0/1 ─ fbus ─ sbus ─ L3 ─ cork ─ DRAM
//                        ┌─ obus ─ serial-TL 1 ══╝
//     chip 1: L1 ─ sbus ─┴─ L2 ─ cork ─ local DRAM
//
// Build and run (sims/verilator):
//   make CONFIG=TLLogNumaSystemConfig -j16
//   make CONFIG=TLLogNumaSystemConfig run-binary BINARY=../../tests/build/numa_pingpong.riscv LOADMEM=1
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
}

class NumaComputeChipConfig extends Config(
  new testchipip.soc.WithChipIdPin ++                                  // chip ID readable at 0x2000
  new chipyard.harness.WithSerialTLTiedOff(tieoffs = Some(Seq(1))) ++  // tie off port 1 if simulated alone
  new testchipip.serdes.WithSerialTL(Seq(
    testchipip.serdes.SerialTLParams(                                   // port 0: harness / fesvr, as in AbstractConfig
      client = Some(testchipip.serdes.SerialTLClientParams(totalIdBits = 4)),
      phyParams = testchipip.serdes.DecoupledExternalSyncSerialPhyParams(phitWidth = 32, flitWidth = 32),
      // fesvr's requests can reach both the local L2 and port 1's window. Together they hand
      // out 256 + a few sink IDs, which needs 9 bits; the default link format has 8.
      bundleParams = testchipip.serdes.TLSerdesser.STANDARD_TLBUNDLE_PARAMS.copy(sinkBits = 9)),
    testchipip.serdes.SerialTLParams(                                   // port 1: to the memory chip
      manager = Some(testchipip.serdes.SerialTLManagerParams(
        cohParams = Seq(testchipip.serdes.ManagerCOHParams(           // coherent: the L1 may Acquire, gets probed
          address = NumaParams.windowBase,
          size    = NumaParams.windowSize)),
        slaveWhere = OBUS,
        isMemoryDevice = true)),
      phyParams = NumaParams.c2cPhy))) ++
  new testchipip.soc.WithOffchipBusClient(SBUS) ++                     // the obus hangs off the sbus
  new testchipip.soc.WithOffchipBus ++
  new SimpleL2RocketConfig)                                            // core, local L2, local DRAM

class NumaMemoryChipConfig extends Config(
  new chipyard.harness.WithSerialTLTiedOff ++                          // no fesvr here; overridden by the chip-to-chip links
  new testchipip.serdes.WithSerialTL(Seq.fill(2)(                      // port i: from compute chip i
    testchipip.serdes.SerialTLParams(
      client = Some(testchipip.serdes.SerialTLClientParams(supportsProbe = true)),
      phyParams = NumaParams.c2cPhy))) ++
  new freechips.rocketchip.subsystem.WithInclusiveCache(nWays = 8, capacityKB = 512) ++  // L3, replaces NoCoresConfig's BroadcastHub
  new freechips.rocketchip.subsystem.WithNBanks(1) ++
  new freechips.rocketchip.subsystem.WithExtMemSize((1L << 30) * 4) ++ // 4 GiB at 0x8000_0000, contains the window
  new chipyard.NoCoresConfig)

// The whole system; the chip configs are parameters so the logging variant can wrap them.
class NumaSystem(chip0: Parameters, chip1: Parameters, chip2: Parameters) extends Config(
  new chipyard.harness.WithAbsoluteFreqHarnessClockInstantiator ++
  new chipyard.harness.WithCustomSuccessFn(cs => cs(0) && cs(1)) ++    // done when both compute chips exit (chip 2 has no fesvr)
  NumaParams.links.map { case (a, pa, b, pb) =>
    new chipyard.harness.WithMultiChipSerialTL(chip0 = a, chip1 = b, chip0portId = pa, chip1portId = pb): Parameters
  }.reduce(_ ++ _) ++
  new chipyard.harness.WithMultiChip(0, chip0) ++
  new chipyard.harness.WithMultiChip(1, chip1) ++
  new chipyard.harness.WithMultiChip(2, chip2))

class NumaSystemConfig extends NumaSystem(
  new NumaComputeChipConfig,
  new NumaComputeChipConfig,
  new NumaMemoryChipConfig)

// Same system with the machine-readable TileLink log (TLMultiChipMessageLog.scala).
// Edge ids: c<chip>.L2 / .cork / .dram / .link on the compute chips, c2.L3 / .cork / .dram on chip 2.
object NumaLog {
  import chipyard.tllog.{TLMultiChipMessageLog, WithTLMultiChipMessageLog}
  def compute = new WithTLMultiChipMessageLog(links = NumaParams.links)
  def memory  = new WithTLMultiChipMessageLog(
    names = TLMultiChipMessageLog.defaultNames + ("InclusiveCache" -> "L3"),
    links = NumaParams.links)
}

class TLLogNumaSystemConfig extends NumaSystem(
  NumaLog.compute ++ new NumaComputeChipConfig,
  NumaLog.compute ++ new NumaComputeChipConfig,
  NumaLog.memory  ++ new NumaMemoryChipConfig)