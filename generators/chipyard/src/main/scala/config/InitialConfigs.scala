package chipyard

import org.chipsalliance.cde.config.Config

// initial config:
//
//   rocket core + L1 I$/D$ (single tile)
//     -> system bus (TileLink crossbar)
//     -> L2 = InclusiveCache
//     -> TLCacheCork -> memory bus -> TLToAXI4
//     -> DRAM
//
// build and run:
//   make CONFIG=SimpleL2RocketConfig -j16
//   make CONFIG=SimpleL2RocketConfig run-binary BINARY=../../tests/build/hello.riscv LOADMEM=1

class SimpleL2RocketConfig extends Config(
  // L2: 8 ways, 512 KiB
  new freechips.rocketchip.subsystem.WithInclusiveCache(nWays = 8, capacityKB = 512) ++
  // one L2 bank
  new freechips.rocketchip.subsystem.WithNBanks(1) ++
  // DRAM: 256 MiB, mapped at 0x8000_0000
  new freechips.rocketchip.subsystem.WithExtMemSize(BigInt(256) << 20) ++
  // memory channel = TLToAXI4 port leaving the chip.
  new freechips.rocketchip.subsystem.WithNMemoryChannels(1) ++
  // one rocket core ("Huge" preset: 32 KiB L1 I$ and D$, 8 ways each, with an FPU).
  new freechips.rocketchip.rocket.WithNHugeCores(1) ++
  // chipyard's defaults for rest
  new chipyard.config.AbstractConfig)

// The same system, plus a log line in the .out file for every TileLink message that goes
// into the L2, from the L2 into the cork, and into the DRAM port
//
// build and run:
//   make CONFIG=TLLogRocketConfig -j16
//   make CONFIG=TLLogRocketConfig run-binary BINARY=../../tests/build/hello.riscv LOADMEM=1
// Use WithTLMessageLog(printData = true) to also print the data beats.
class TLLogRocketConfig extends Config(
  new chipyard.tllog.WithTLMultiChipMessageLog ++
  new SimpleL2RocketConfig)

// Dual core setup
class DualL2RocketConfig extends Config(
  new freechips.rocketchip.subsystem.WithInclusiveCache(nWays = 8, capacityKB = 512) ++
  new freechips.rocketchip.subsystem.WithNBanks(1) ++
  new freechips.rocketchip.subsystem.WithExtMemSize(BigInt(256) << 20) ++
  new freechips.rocketchip.subsystem.WithNMemoryChannels(1) ++
  new freechips.rocketchip.rocket.WithNHugeCores(2) ++
  new chipyard.config.AbstractConfig)
 
// Two cores with the TileLink message log, for tests/pingpong.c:
//   make CONFIG=TLLogDualRocketConfig -j16
//   make CONFIG=TLLogDualRocketConfig run-binary BINARY=../../tests/build/pingpong.riscv LOADMEM=1
class TLLogDualRocketConfig extends Config(
  new chipyard.tllog.WithTLMultiChipMessageLog ++
  new DualL2RocketConfig)

// Chipyard's two-chip reference (ChipletConfigs.scala) with the TileLink log:
//   chip 0 = Rocket + L1s, no L2, no DRAM; its DRAM range is a coherent window over serial-TL
//   chip 1 = no cores, BroadcastHub + 4 GiB DRAM, reached from chip 0 over serial-TL
// Each chip has its own Parameters, so the log fragment goes into each chip's config.
// Edges: c0.link (into chip 0's serial-TL port 1), c1.hub (into chip 1's BroadcastHub),
// c1.dram (into chip 1's DRAM port).
//   make CONFIG=TLLogMultiSimLLCChipletRocketConfig -j16
//   make CONFIG=TLLogMultiSimLLCChipletRocketConfig run-binary BINARY=../../tests/build/hello.riscv LOADMEM=1
object LLCChipletLinks {
  // (chipA, portA, chipB, portB), used for the harness wiring and the log
  val links: Seq[(Int, Int, Int, Int)] = Seq((0, 1, 1, 0))
}
 
class TLLogMultiSimLLCChipletRocketConfig extends Config(
  new chipyard.harness.WithAbsoluteFreqHarnessClockInstantiator ++
  new chipyard.harness.WithMultiChipSerialTL(chip0=0, chip1=1, chip0portId=1, chip1portId=0) ++
  new chipyard.harness.WithMultiChip(0,
    new chipyard.tllog.WithTLMultiChipMessageLog(links = LLCChipletLinks.links) ++
    new RocketCoreChipletConfig) ++
  new chipyard.harness.WithMultiChip(1,
    new chipyard.tllog.WithTLMultiChipMessageLog(links = LLCChipletLinks.links) ++
    new LLCChipletConfig))

// Two cache levels in one chip
//   core ─ L1s ─ sbus ─ L2 (ProbableInclusiveCache, 16 KiB) ─ L3 (InclusiveCache, 16 lines) ─ cork ─ DRAM
// The tiny L3 keeps taking lines back from the L2, so even hello.riscv exercises outer probes.
// Edges: c0.L2 (into the L2), c0.L3 (into the L3), c0.cork, c0.dram.
//   make CONFIG=TLLogTwoLevelRocketConfig run-binary BINARY=../../tests/build/hello.riscv LOADMEM=1
//   make CONFIG=TLLogTwoLevelDualRocketConfig run-binary BINARY=../../tests/build/pingpong.riscv LOADMEM=1
object TwoLevel {
  import chipyard.numa.{InclusiveCacheLevelParams, WithTwoLevelInclusiveCache}
  def caches = new WithTwoLevelInclusiveCache(
    inner = InclusiveCacheLevelParams(nWays = 4, capacityKB = 16),
    outer = InclusiveCacheLevelParams(nWays = 2, capacityKB = 1))  // 2 ways x 8 sets = 16 lines
  def log = new chipyard.tllog.WithTLMultiChipMessageLog(names =
    chipyard.tllog.TLMultiChipMessageLog.defaultNames + ("ProbableInclusiveCache" -> "L2") + ("InclusiveCache" -> "L3"))
}
 
class TLLogTwoLevelRocketConfig extends Config(
  TwoLevel.log ++
  TwoLevel.caches ++
  new SimpleL2RocketConfig)
 
class TLLogTwoLevelDualRocketConfig extends Config(
  TwoLevel.log ++
  TwoLevel.caches ++
  new DualL2RocketConfig)