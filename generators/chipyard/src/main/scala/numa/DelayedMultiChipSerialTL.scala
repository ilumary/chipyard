package chipyard.numa

import chisel3._
import chisel3.util.Pipe

import chipyard.harness.{HasHarnessInstantiators, MultiHarnessBinder}
import chipyard.iobinders.SerialTLPort
import testchipip.serdes.CreditedSourceSyncPhitIO

// ---------------------------------------------------------------------------------------
// Chip-to-chip serial-TL link with a fixed one-way latency.
//
// Same as Chipyard's WithMultiChipSerialTL for two credited source-synchronous ports
// (CreditedSourceSyncSerialPhyParams on both ends), except that each direction passes through
// delayCycles registers clocked by the sender's link clock (clock_out) and reset by its
// reset_out. Credit returns travel in the same phit stream, so they are delayed as well:
// the credit loop grows by 2 * delayCycles link cycles, so size flitBufferSz for it
// (NumaLink in config/NumaConfigs.scala does).
//
// The registers live in the test harness, not in the chips: this models the wire, PHY and
// controller latency of a real link without changing the chips' RTL.
// delayCycles = 0 behaves exactly like WithMultiChipSerialTL.
// ---------------------------------------------------------------------------------------
class WithDelayedMultiChipSerialTL(
  chip0: Int, chip1: Int,
  chip0portId: Int = 0, chip1portId: Int = 0,
  delayCycles: Int = 0           // one-way latency in link clock cycles
) extends MultiHarnessBinder(
  chip0, chip1,
  (p0: SerialTLPort) => p0.portId == chip0portId,
  (p1: SerialTLPort) => p1.portId == chip1portId,
  (th: HasHarnessInstantiators, p0: SerialTLPort, p1: SerialTLPort) => {
    require(delayCycles >= 0, s"link delay must be >= 0, got $delayCycles")
    (p0.io, p1.io) match {
      case (a: CreditedSourceSyncPhitIO, b: CreditedSourceSyncPhitIO) =>
        a.clock_in := b.clock_out
        b.clock_in := a.clock_out
        a.reset_in := b.reset_out
        b.reset_in := a.reset_out
        // b -> a: sampled by a with b's clock, so the delay line runs in b's clock domain
        a.in := withClockAndReset(b.clock_out, b.reset_out) { Pipe(b.out, delayCycles) }
        b.in := withClockAndReset(a.clock_out, a.reset_out) { Pipe(a.out, delayCycles) }
      case (x, y) =>
        throw new IllegalArgumentException(
          s"WithDelayedMultiChipSerialTL needs credited source-sync PHYs on both ends " +
          s"(chip $chip0 port $chip0portId: ${x.getClass.getSimpleName}, " +
          s"chip $chip1 port $chip1portId: ${y.getClass.getSimpleName})")
    }
  }
)