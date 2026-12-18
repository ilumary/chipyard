package chipyard.tllog

import chisel3._
import chisel3.util._

import org.chipsalliance.cde.config.Config
import org.chipsalliance.diplomacy.nodes.BaseNode

import freechips.rocketchip.tilelink._

// Prints every TileLink message on selected connections ("edges") into the simulation's
// .out file, one line per message, e.g.
//
//   [TL] 41237 L1s->L2     A AcquireBlock NtoB    src=0 addr=0x80001040 bytes=64
//
// How it works: Rocket Chip already puts a protocol checker (a TLMonitor) on every
// TileLink edge, and the config key TLMonitorBuilder decides which class is used.
// WithTLMessageLog swaps in TLLoggingMonitor, which does all the normal checks and
// additionally prints. Only edges whose receiving module is listed in `sinks` get the
// logger; all others keep the normal monitor.
//
// The prints only appear when the simulator runs with +verbose, which `make run-binary`
// does by default (`run-binary-fast` does not).

object TLMessageLog {
  val defaultSinks: Map[String, String] = Map(
    "InclusiveCache" -> "L1s->L2",
    "TLCacheCork"-> "L2->cork",
    "TLToAXI4"-> "mbus->AXI4"
  )

  // The node on the receiving side of an edge. Diplomacy records the path that the
  // manager parameters took; its head is the node this edge flows into.
  def sinkNode(edge: TLEdge): Option[BaseNode] =
    edge.slave.slaves.headOption.flatMap(_.nodePath.headOption)

  def labelFor(edge: TLEdge, sinks: Map[String, String]): Option[String] =
    sinkNode(edge).flatMap(n => sinks.get(n.lazyModule.getClass.getSimpleName))

  def pathOf(n: BaseNode): String =
    (n.lazyModule +: n.lazyModule.parents).reverse.map(_.name).mkString(".")

  // Opcode and permission encodings from the TileLink spec (1.9.3, Tables 13 and 31).
  val aOps  = Seq(0 -> "PutFullData", 1 -> "PutPartialData", 2 -> "ArithmeticData", 3 -> "LogicalData",
                  4 -> "Get", 5 -> "Intent", 6 -> "AcquireBlock", 7 -> "AcquirePerm")
  val bOps  = Seq(0 -> "PutFullData", 1 -> "PutPartialData", 2 -> "ArithmeticData", 3 -> "LogicalData",
                  4 -> "Get", 5 -> "Intent", 6 -> "ProbeBlock", 7 -> "ProbePerm")
  val cOps  = Seq(0 -> "AccessAck", 1 -> "AccessAckData", 2 -> "HintAck",
                  4 -> "ProbeAck", 5 -> "ProbeAckData", 6 -> "Release", 7 -> "ReleaseData")
  val dOps  = Seq(0 -> "AccessAck", 1 -> "AccessAckData", 2 -> "HintAck",
                  4 -> "Grant", 5 -> "GrantData", 6 -> "ReleaseAck")
  val grow  = Seq(0 -> "NtoB", 1 -> "NtoT", 2 -> "BtoT")                    // Acquire
  val cap   = Seq(0 -> "toT",  1 -> "toB",  2 -> "toN")                     // Probe, Grant
  val prune = Seq(0 -> "TtoB", 1 -> "TtoN", 2 -> "BtoN",                    // ProbeAck, Release
                  3 -> "TtoT", 4 -> "BtoB", 5 -> "NtoN")
}

class TLLoggingMonitor(args: TLMonitorArgs, label: String, printData: Boolean)
    extends TLMonitor(args) {
  import TLMessageLog._

  private val tlogEdge = args.edge
  private val tlogIn   = io.in
  private val tlogTag  = label.padTo(11, ' ')

  private val tlogCycle = RegInit(0.U(64.W))
  tlogCycle := tlogCycle + 1.U

  private val tlogLegendDone = RegInit(false.B)
  when (!tlogLegendDone) {
    tlogLegendDone := true.B
    val into = sinkNode(tlogEdge).map(pathOf).getOrElse("?")
    printf(cf"[TL] legend $label = edge into $into\n")
    tlogEdge.master.masters.foreach { m =>
      printf(cf"[TL] legend $label   src ${m.sourceId.start}-${m.sourceId.end - 1} = ${m.name}\n")
    }
  }

  private def tlogChannel(
    ch:       String,
    fire:     Bool,
    first:    Bool,
    opcode:   UInt,
    param:    UInt,
    ops:      Seq[(Int, String)],
    permOps:  Set[Int],
    perms:    Seq[(Int, String)],
    fields:   Printable
  ): Unit = {
    for ((op, opName) <- ops) {
      if (permOps.contains(op)) {
        for ((pv, pName) <- perms) {
          when (fire && first && opcode === op.U && param === pv.U) {
            printf(cf"[TL] $tlogCycle%d $tlogTag $ch ${(opName + " " + pName).padTo(20, ' ')} " + fields)
          }
        }
      } else {
        when (fire && first && opcode === op.U) {
          printf(cf"[TL] $tlogCycle%d $tlogTag $ch ${opName.padTo(20, ' ')} " + fields)
        }
      }
    }
  }

  private def tlogData(ch: String, fire: Bool, hasData: Bool, data: UInt): Unit =
    if (printData) {
      when (fire && hasData) { printf(cf"[TL] $tlogCycle%d $tlogTag $ch   data 0x$data%x\n") }
    }

  // Channel A: requests from client to manager
  private val tlogA = tlogIn.a
  private val tlogABytes = 1.U << tlogA.bits.size
  tlogChannel("A", tlogA.fire, tlogEdge.first(tlogA.bits, tlogA.fire), tlogA.bits.opcode, tlogA.bits.param,
    aOps, Set(6, 7), grow,
    cf"src=${tlogA.bits.source}%d addr=0x${tlogA.bits.address}%x bytes=$tlogABytes%d\n")
  tlogData("A", tlogA.fire, tlogEdge.hasData(tlogA.bits), tlogA.bits.data)

  // Channel D: responses from manager to client
  private val tlogD = tlogIn.d
  private val tlogDBytes = 1.U << tlogD.bits.size
  tlogChannel("D", tlogD.fire, tlogEdge.first(tlogD.bits, tlogD.fire), tlogD.bits.opcode, tlogD.bits.param,
    dOps, Set(4, 5), cap,
    cf"src=${tlogD.bits.source}%d sink=${tlogD.bits.sink}%d bytes=$tlogDBytes%d denied=${tlogD.bits.denied}%d\n")
  tlogData("D", tlogD.fire, tlogEdge.hasData(tlogD.bits), tlogD.bits.data)

  // Channels B, C, E only exist on TL-C edges
  if (tlogEdge.bundle.hasBCE) {
    val b = tlogIn.b
    val bBytes = 1.U << b.bits.size
    tlogChannel("B", b.fire, tlogEdge.first(b.bits, b.fire), b.bits.opcode, b.bits.param,
      bOps, Set(6, 7), cap,
      cf"src=${b.bits.source}%d addr=0x${b.bits.address}%x bytes=$bBytes%d\n")

    val c = tlogIn.c
    val cBytes = 1.U << c.bits.size
    tlogChannel("C", c.fire, tlogEdge.first(c.bits, c.fire), c.bits.opcode, c.bits.param,
      cOps, Set(4, 5, 6, 7), prune,
      cf"src=${c.bits.source}%d addr=0x${c.bits.address}%x bytes=$cBytes%d\n")
    tlogData("C", c.fire, tlogEdge.hasData(c.bits), c.bits.data)

    val e = tlogIn.e
    when (e.fire) {
      printf(cf"[TL] $tlogCycle%d $tlogTag E ${"GrantAck".padTo(20, ' ')} sink=${e.bits.sink}%d\n")
    }
  }
}

// Put this at the top of a config to log the edges named in `sinks`.
// printData = true also prints every data beat (8 bytes per line on Rocket's buses).
class WithTLMessageLog(
  sinks: Map[String, String] = TLMessageLog.defaultSinks,
  printData: Boolean = false
) extends Config((site, here, up) => {
  case TLMonitorBuilder => {
    val previous = up(TLMonitorBuilder)
    (args: TLMonitorArgs) => TLMessageLog.labelFor(args.edge, sinks) match {
      case Some(label) => new TLLoggingMonitor(args, label, printData)
      case None        => previous(args)
    }
  }
})
