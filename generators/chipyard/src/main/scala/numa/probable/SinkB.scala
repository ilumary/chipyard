package chipyard.numa.probable

import chisel3._
import chisel3.util._
import freechips.rocketchip.tilelink._

/** Takes probes from outside ("give this line back") and turns them into requests for the Scheduler.
  *
  * Not part of the original cache. Modelled on SinkX, which does the same for flushes.
  */
class SinkB(params: InclusiveCacheParameters) extends Module
{
  val io = IO(new Bundle {
    val req = Decoupled(new FullRequest(params))
    val b = Flipped(Decoupled(new TLBundleB(params.outer.bundle)))
  })

  // No restrictions on the type of buffer
  val b = params.micro.outerBuf.b(io.b)
  val (tag, set, _) = params.parseAddress(b.bits.address)

  b.ready := io.req.ready
  io.req.valid := b.valid
  assert (!b.valid || b.bits.opcode === TLMessages.Probe, "Only probes are supported on outer B")
  assert (!b.valid || b.bits.param =/= TLPermissions.toT, "Probes that let us keep write permission are not supported")

  io.req.bits.prio               := VecInit(2.U(3.W).asBools) // A=001, B=010, C=100
  io.req.bits.control.flush      := false.B
  io.req.bits.control.invalidate := false.B
  io.req.bits.opcode             := b.bits.opcode
  io.req.bits.param              := b.bits.param // what we may keep: toN = nothing, toB = a read-only copy
  io.req.bits.size               := params.offsetBits.U
  // Not used for probes, but it must be a legal inner source (see SinkX)
  io.req.bits.source             := params.inner.client.clients.map(_.sourceId.start).min.U
  io.req.bits.offset             := 0.U
  io.req.bits.set                := set
  io.req.bits.tag                := tag
  io.req.bits.put                := 0.U
}
