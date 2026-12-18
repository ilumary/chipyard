package chipyard.tllog

import chisel3._
import chisel3.util._

import scala.collection.mutable

import org.chipsalliance.cde.config.Config
import org.chipsalliance.diplomacy.nodes.BaseNode

import freechips.rocketchip.tilelink._
import freechips.rocketchip.subsystem.CacheBlockBytes
import freechips.rocketchip.prci.ClockSinkDomain

// =====================================================================================
// TLMultiChipMessageLog: machine-readable TileLink log for single- and multi-chip sims.
// All TLLog* configs use this log. The older TLMessageLog.scala is no longer used.
//
// Every record is one line in the simulation's .out file:
//
//   [TLX] {json}
//
// Strip the "[TLX] " prefix and each line is one JSON object with a field "r" (record type).
// Numbers may be padded with spaces (Verilog %d); that is still valid JSON.
// Hex values are JSON strings ("0x0080001040"), zero-padded.
//
// ---- Record "edge": one per logged connection, printed once right after reset ----------
//   e      unique edge id, "c<chip>.<name>" (e.g. "c0.L2", "c2.L3"); a second edge with the
//          same name in the same chip gets "#2", "#3", ...
//   chip   chip index (from the top module name chiptop<N>; single-chip sims are chip 0)
//   name   short name of the receiving module (from the `names` map, by class name)
//   class  Scala class of the receiving module (InclusiveCache, TLSerdesser, ...)
//   sink   instance path of the receiving module
//   from   instance path of the module that drives this edge
//   tlc    true if the edge has channels B, C, E (TL-C)
//   beat   bytes per beat;  block  cache line size in bytes
//   port   serial-TL port number if the receiving module is a serial-TL port, else null
//   peer   "<chip>:<port>" at the other end of that port (from `links`), else null
//
// ---- Record "client": one per client (requester) on an edge, printed with its edge -----
//   e      edge id;  cl  client index on this edge (messages refer to it)
//   src    [first, last] source IDs this client uses on this edge
//   name   client name, spaces replaced by "_" (e.g. "Core_0_DCache", "L2_InclusiveCache")
//   kind   "cache"    holds lines and gets probed (L1 D$, an L2 seen from below, ...)
//          "uncached" only Get/Put (I$, debug, the merged non-caching clients of a link)
//          "proxy"    stands for agents behind a serial-TL port (names serial_tl_<port>_<slot>)
//          "empty"    unused serial-TL slot
//   probe  true if TileLink says the client can be probed
//   node   instance path of the node the client originates from
//   port, slot  serial-TL port and slot this client belongs to (link edges and proxies), else null
//   peer   "<chip>:<port>" at the other end of that port, else null (null for a proxy = the
//          harness / fesvr)
//
// ---- Record "msg": one per TileLink message (first beat only) ------------------------
//   t      clock cycles since this chip left reset, counted on the edge's clock
//          (in the NUMA configs every logged edge runs at 500 MHz, so t is comparable across chips)
//   e, cl  edge id and client index; together they name the agent this message is from or to
//   ch     "A".."E";  op  TileLink opcode name;  param  permission/atomic name, or null
//   src    source ID;  sink  sink ID (D Grant/GrantData and E), else null
//   addr   address of the request. Channels D and E carry no address on the wire; the logger
//          fills in the address of the request they answer (D: the A request with the same
//          source, or the Release for ReleaseAck; E: the Grant with the same sink).
//   size   bytes in the message (null for E);  denied  D only, else null
//
// ---- Record "data" (only with printData = true): one per data beat --------------------
//   t, e, ch, src, beat (index within the message), data (hex)
//
// Ordering: within one edge and one cycle, records appear in channel order A, B, C, D, E.
// Across edges there is no ordering beyond t.
//
// How a visualizer tracks which line lives in which cache: for every (edge, cl) with
// kind = "cache", apply the permission changes on that edge:
//   D Grant/GrantData param toT/toB    -> the client now holds the line with T/B
//   C ProbeAck*/Release* param XtoY    -> the client now holds the line with Y (N = gone)
// One cache can appear on several edges (the D$ on the L2 edge for local lines and on the
// link edge for remote lines); join them by (chip, name). A cache that is also a manager
// (L2, L3) is the sink of its inner edge and a client on its outer edge (cork, link); join
// those by chip and path ("sink" of one = "node" of the other).
// Across chips: a proxy on chip X (port p, slot s, peer "Y:q") stands for the client with
// slot s on chip Y's edge whose port is q.
// =====================================================================================

object TLMultiChipMessageLog {
  // Class name of the receiving module -> short name used in edge ids.
  val defaultNames: Map[String, String] = Map(
    "InclusiveCache" -> "L2",
    "TLCacheCork" -> "cork",
    "TLToAXI4" -> "dram",
    "TLSerdesser" -> "link",
    "TLBroadcast" -> "hub",
    "ProbableInclusiveCache" -> "L2p")

  case class ClientInfo(idx: Int, lo: Int, hi: Int, name: String, kind: String, probe: Boolean,
                        node: String, port: Option[Int], slot: Option[Int], peer: Option[String])
  case class EdgeInfo(id: String, chip: Int, name: String, cls: String, sink: String, from: String,
                      tlc: Boolean, beat: Int, block: Int, port: Option[Int], peer: Option[String],
                      clients: Seq[ClientInfo])

  // ---- elaboration-time helpers -------------------------------------------------------
  def sinkNode(edge: TLEdge): Option[BaseNode]   = edge.manager.managers.headOption.flatMap(_.nodePath.headOption)
  def sourceNode(edge: TLEdge): Option[BaseNode] = edge.client.clients.headOption.flatMap(_.nodePath.headOption)
  def pathOf(n: BaseNode): String = (n.lazyModule +: n.lazyModule.parents).reverse.map(_.name).mkString(".")
  private def rootOf(n: BaseNode): AnyRef = (n.lazyModule +: n.lazyModule.parents).last

  private val ChipPath  = """chiptop(\d+)(\..*)?""".r
  private val OutPort   = """.*port_named_serial_tl_(\d+)_out.*""".r
  private val SerialTLDomain = """SerialTL(\d+)""".r
  private val ProxyName = """serial_tl_(\d+)_(\d+)""".r

  def clean(s: String): String = s.trim.replaceAll("""[\s"\\]+""", "_")

  def peerOf(chip: Int, port: Int, links: Seq[(Int, Int, Int, Int)]): Option[String] =
    links.collectFirst {
      case (a, pa, b, pb) if a == chip && pa == port => s"$b:$pb"
      case (a, pa, b, pb) if b == chip && pb == port => s"$a:$pa"
    }

  // Edge ids must be unique per chip. Keyed by the chip's top LazyModule, so state from an
  // earlier elaboration in the same JVM is never reused.
  private val usedIds = mutable.WeakHashMap[AnyRef, mutable.Map[String, Int]]()
  private def uniqueId(root: AnyRef, id: String): String = usedIds.synchronized {
    val m = usedIds.getOrElseUpdate(root, mutable.Map[String, Int]())
    val n = m.getOrElse(id, 0) + 1
    m(id) = n
    if (n == 1) id else s"$id#$n"
  }

  // None = do not log this edge (receiver not in `names`, or outside a chip, e.g. harness).
  def edgeInfo(edge: TLEdge, names: Map[String, String], links: Seq[(Int, Int, Int, Int)]): Option[EdgeInfo] =
    for {
      sink <- sinkNode(edge)
      cls   = sink.lazyModule.getClass.getSimpleName
      name <- names.get(cls)
      path  = pathOf(sink)
      chip <- (path match { case ChipPath(c, _) => Some(c.toInt); case _ => None })
    } yield {
      val from = sourceNode(edge).map(pathOf).getOrElse("?")
      // Port number of a serial-TL port: from its clock domain ("SerialTL<n>"), else from the
      // bus coupler that feeds it ("port_named_serial_tl_<n>_out").
      val port =
        if (cls != "TLSerdesser") None
        else sink.lazyModule.parents.headOption
          .collect { case d: ClockSinkDomain => d.clockSinkParams.name }.flatten
          .collect { case SerialTLDomain(p) => p.toInt }
          .orElse(from match { case OutPort(p) => Some(p.toInt); case _ => None })
      val clients = edge.client.clients.zipWithIndex.map { case (c, i) =>
        val (cport, slot) = c.name match {
          case ProxyName(p, s)     => (Some(p.toInt), Some(s.toInt))
          case _ if port.isDefined => (port, Some(c.sourceId.start / math.max(1, c.sourceId.size)))
          case _                   => (None, None)
        }
        val kind = c.name match {
          case ProxyName(_, _)              => "proxy"
          case "TLSourceAdjusterNullClient" => "empty"
          case "TLSourceCombiner"           => "uncached"
          case _                            => if (c.supports.probe.none) "uncached" else "cache"
        }
        ClientInfo(i, c.sourceId.start, c.sourceId.end - 1, clean(c.name), kind, !c.supports.probe.none,
          c.nodePath.lastOption.map(pathOf).getOrElse("?"), cport, slot, cport.flatMap(peerOf(chip, _, links)))
      }
      EdgeInfo(uniqueId(rootOf(sink), s"c$chip.$name"), chip, name, cls, path, from,
        edge.bundle.hasBCE, edge.manager.beatBytes, edge.params(CacheBlockBytes),
        port, port.flatMap(peerOf(chip, _, links)), clients)
    }

  // ---- JSON for the constant records ----------------------------------------------------
  def js(s: String): String = "\"" + s.replace("\\", "\\\\").replace("\"", "\\\"") + "\""
  private def jo(o: Option[Any]): String = o match {
    case Some(s: String) => js(s)
    case Some(x)         => x.toString
    case None            => "null"
  }
  private def obj(kv: (String, String)*): String =
    "[TLX] {" + kv.map { case (k, v) => js(k) + ":" + v }.mkString(",") + "}\n"

  def edgeRecord(e: EdgeInfo): String = obj(
    "r" -> js("edge"), "e" -> js(e.id), "chip" -> e.chip.toString, "name" -> js(e.name),
    "class" -> js(e.cls), "sink" -> js(e.sink), "from" -> js(e.from), "tlc" -> e.tlc.toString,
    "beat" -> e.beat.toString, "block" -> e.block.toString, "port" -> jo(e.port), "peer" -> jo(e.peer))

  def clientRecord(e: EdgeInfo, c: ClientInfo): String = obj(
    "r" -> js("client"), "e" -> js(e.id), "cl" -> c.idx.toString, "src" -> s"[${c.lo},${c.hi}]",
    "name" -> js(c.name), "kind" -> js(c.kind), "probe" -> c.probe.toString, "node" -> js(c.node),
    "port" -> jo(c.port), "slot" -> jo(c.slot), "peer" -> jo(c.peer))

  // ---- JSON pieces for hardware values -------------------------------------------------
  def jsonP(kv: Seq[(String, Printable)]): Printable = {
    val parts = kv.zipWithIndex.flatMap { case ((k, v), i) =>
      Seq(PString((if (i == 0) "{" else ",") + js(k) + ":"), v)
    }
    Printables(PString("[TLX] ") +: parts :+ PString("}\n"))
  }
  def strP(s: String): Printable = PString(js(s))
  def numP(x: UInt): Printable   = Decimal(x)
  def hexP(x: UInt): Printable   = Printables(Seq(PString("\"0x"), Hexadecimal(x), PString("\"")))
  val nullP: Printable           = PString("null")

  // ---- opcode and param names (TileLink spec 1.9.3) ------------------------------------
  type Ops = Seq[(Int, String, Seq[(Int, String)])]
  val grow  = Seq(0 -> "NtoB", 1 -> "NtoT", 2 -> "BtoT")
  val cap   = Seq(0 -> "toT", 1 -> "toB", 2 -> "toN")
  val prune = Seq(0 -> "TtoB", 1 -> "TtoN", 2 -> "BtoN", 3 -> "TtoT", 4 -> "BtoB", 5 -> "NtoN")
  val arith = Seq(0 -> "MIN", 1 -> "MAX", 2 -> "MINU", 3 -> "MAXU", 4 -> "ADD")
  val logic = Seq(0 -> "XOR", 1 -> "OR", 2 -> "AND", 3 -> "SWAP")
  val hint  = Seq(0 -> "PrefetchRead", 1 -> "PrefetchWrite")
  val noParam = Seq.empty[(Int, String)]
  val aOps: Ops = Seq((0, "PutFullData", noParam), (1, "PutPartialData", noParam), (2, "ArithmeticData", arith),
                      (3, "LogicalData", logic), (4, "Get", noParam), (5, "Intent", hint),
                      (6, "AcquireBlock", grow), (7, "AcquirePerm", grow))
  val bOps: Ops = Seq((0, "PutFullData", noParam), (1, "PutPartialData", noParam), (2, "ArithmeticData", arith),
                      (3, "LogicalData", logic), (4, "Get", noParam), (5, "Intent", hint),
                      (6, "ProbeBlock", cap), (7, "ProbePerm", cap))
  val cOps: Ops = Seq((0, "AccessAck", noParam), (1, "AccessAckData", noParam), (2, "HintAck", noParam),
                      (4, "ProbeAck", prune), (5, "ProbeAckData", prune), (6, "Release", prune), (7, "ReleaseData", prune))
  val dOps: Ops = Seq((0, "AccessAck", noParam), (1, "AccessAckData", noParam), (2, "HintAck", noParam),
                      (4, "Grant", cap), (5, "GrantData", cap), (6, "ReleaseAck", noParam))
}

class TLMultiChipLoggingMonitor(args: TLMonitorArgs, mclInfo: TLMultiChipMessageLog.EdgeInfo, mclPrintData: Boolean)
    extends TLMonitor(args) {
  import TLMultiChipMessageLog.{Ops, edgeRecord, clientRecord, jsonP, strP, numP, hexP, nullP, aOps, bOps, cOps, dOps}

  private val mclEdge  = args.edge
  private val mclIn    = io.in
  private val mclTLC   = mclEdge.bundle.hasBCE
  private val mclAddrW = mclEdge.bundle.addressBits

  private def mclW(x: UInt): UInt = if (x.getWidth == 0) 0.U(1.W) else x   // avoid zero-width fields
  private def mclTable(index: UInt, width: Int) = Mem(1 << index.getWidth, UInt(width.W))  // one entry per index value

  private val mclCycle = RegInit(0.U(64.W))
  mclCycle := mclCycle + 1.U

  // Topology records, once after reset.
  private val mclDeclared = RegInit(false.B)
  when (!mclDeclared) {
    mclDeclared := true.B
    printf(PString(edgeRecord(mclInfo)))
    mclInfo.clients.foreach(c => printf(PString(clientRecord(mclInfo, c))))
  }

  // Client index on this edge for a source ID (mclInfo.clients.size = no match).
  private def mclClient(src: UInt): UInt =
    MuxCase(mclInfo.clients.size.U, mclEdge.client.clients.zipWithIndex.map { case (c, i) => c.sourceId.contains(src) -> i.U })

  // One printf per (opcode, param) so that names are constant strings.
  private def mclEmit(ch: String, fire: Bool, opcode: UInt, param: UInt, ops: Ops,
                      fields: Int => Seq[(String, Printable)]): Unit =
    for ((op, opName, params) <- ops) {
      val variants: Seq[(Option[Int], Printable)] =
        if (params.isEmpty) Seq(None -> nullP) else params.map { case (v, n) => Some(v) -> strP(n) }
      for ((pv, paramP) <- variants) {
        when (fire && opcode === op.U && pv.map(v => param === v.U).getOrElse(true.B)) {
          printf(jsonP(Seq("r" -> strP("msg"), "t" -> numP(mclCycle), "e" -> strP(mclInfo.id), "ch" -> strP(ch),
                           "op" -> strP(opName), "param" -> paramP) ++ fields(op)))
        }
      }
    }

  private def mclData(ch: String, fire: Bool, hasData: Bool, src: UInt, beat: => UInt, data: UInt): Unit =
    if (mclPrintData) when (fire && hasData) {
      printf(jsonP(Seq("r" -> strP("data"), "t" -> numP(mclCycle), "e" -> strP(mclInfo.id), "ch" -> strP(ch),
                       "src" -> numP(mclW(src)), "beat" -> numP(mclW(beat)), "data" -> hexP(data))))
    }

  // ---- A ------------------------------------------------------------------------------
  private val mclA     = mclIn.a
  private val mclASrc  = mclW(mclA.bits.source)
  private val mclAFire = mclA.fire && mclEdge.first(mclA.bits, mclA.fire)
  private val mclACl   = mclClient(mclA.bits.source)
  private val mclAAddr = mclTable(mclASrc, mclAddrW)                  // address of the last A request per source
  when (mclAFire) { mclAAddr(mclASrc) := mclA.bits.address }
  mclEmit("A", mclAFire, mclA.bits.opcode, mclA.bits.param, aOps, _ => Seq(
    "cl" -> numP(mclACl), "src" -> numP(mclASrc), "sink" -> nullP,
    "addr" -> hexP(mclA.bits.address), "size" -> numP(1.U << mclA.bits.size), "denied" -> nullP))
  mclData("A", mclA.fire, mclEdge.hasData(mclA.bits), mclA.bits.source, mclEdge.count(mclA)._4, mclA.bits.data)

  // ---- B, C (TL-C only) -----------------------------------------------------------------
  private val mclCRel  = WireDefault(false.B)                         // a Release starts this cycle
  private val mclCSrc  = WireDefault(0.U(mclASrc.getWidth.W))
  private val mclCAdr  = WireDefault(0.U(mclAddrW.W))
  private val mclCAddr = if (mclTLC) Some(mclTable(mclASrc, mclAddrW)) else None  // address of the last Release per source
  if (mclTLC) {
    val b = mclIn.b
    val bFire = b.fire && mclEdge.first(b.bits, b.fire)
    val bCl = mclClient(b.bits.source)
    mclEmit("B", bFire, b.bits.opcode, b.bits.param, bOps, _ => Seq(
      "cl" -> numP(bCl), "src" -> numP(mclW(b.bits.source)), "sink" -> nullP,
      "addr" -> hexP(b.bits.address), "size" -> numP(1.U << b.bits.size), "denied" -> nullP))
    mclData("B", b.fire, mclEdge.hasData(b.bits), b.bits.source, mclEdge.count(b)._4, b.bits.data)

    val c = mclIn.c
    val cSrc = mclW(c.bits.source)
    val cFire = c.fire && mclEdge.first(c.bits, c.fire)
    val cCl = mclClient(c.bits.source)
    val isRel = c.bits.opcode === TLMessages.Release || c.bits.opcode === TLMessages.ReleaseData
    when (cFire && isRel) { mclCAddr.get(cSrc) := c.bits.address }
    mclCRel := cFire && isRel
    mclCSrc := cSrc
    mclCAdr := c.bits.address
    mclEmit("C", cFire, c.bits.opcode, c.bits.param, cOps, _ => Seq(
      "cl" -> numP(cCl), "src" -> numP(cSrc), "sink" -> nullP,
      "addr" -> hexP(c.bits.address), "size" -> numP(1.U << c.bits.size), "denied" -> nullP))
    mclData("C", c.fire, mclEdge.hasData(c.bits), c.bits.source, mclEdge.count(c)._4, c.bits.data)
  }

  // ---- D ------------------------------------------------------------------------------
  private val mclD     = mclIn.d
  private val mclDSrc  = mclW(mclD.bits.source)
  private val mclDFire = mclD.fire && mclEdge.first(mclD.bits, mclD.fire)
  private val mclDCl   = mclClient(mclD.bits.source)
  // Address of the request this D answers (with bypass for a request in the same cycle).
  private val mclDAddrA = Mux(mclAFire && mclASrc === mclDSrc, mclA.bits.address, mclAAddr(mclDSrc))
  private val mclDAddr  = mclCAddr match {
    case Some(cAddr) =>
      val fromC = Mux(mclCRel && mclCSrc === mclDSrc, mclCAdr, cAddr(mclDSrc))
      Mux(mclD.bits.opcode === TLMessages.ReleaseAck, fromC, mclDAddrA)
    case None => mclDAddrA
  }
  mclEmit("D", mclDFire, mclD.bits.opcode, mclD.bits.param, dOps, op => Seq(
    "cl" -> numP(mclDCl), "src" -> numP(mclDSrc),
    "sink" -> (if (op == 4 || op == 5) numP(mclW(mclD.bits.sink)) else nullP),
    "addr" -> hexP(mclDAddr), "size" -> numP(1.U << mclD.bits.size), "denied" -> numP(mclD.bits.denied)))
  mclData("D", mclD.fire, mclEdge.hasData(mclD.bits), mclD.bits.source, mclEdge.count(mclD)._4, mclD.bits.data)

  // ---- E (TL-C only) --------------------------------------------------------------------
  if (mclTLC) {
    val e = mclIn.e
    val eSink   = mclW(e.bits.sink)
    val dSink   = mclW(mclD.bits.sink)
    val isGrant = mclD.bits.opcode === TLMessages.Grant || mclD.bits.opcode === TLMessages.GrantData
    val gSrc    = mclTable(dSink, mclDSrc.getWidth)                   // per sink: source and address of its Grant
    val gAddr   = mclTable(dSink, mclAddrW)
    when (mclDFire && isGrant) { gSrc(dSink) := mclDSrc; gAddr(dSink) := mclDAddr }
    val bypass  = mclDFire && isGrant && dSink === eSink
    val eSrc    = Mux(bypass, mclDSrc, gSrc(eSink))
    val eAddr   = Mux(bypass, mclDAddr, gAddr(eSink))
    val eCl     = mclClient(eSrc)
    when (e.fire) {
      printf(jsonP(Seq("r" -> strP("msg"), "t" -> numP(mclCycle), "e" -> strP(mclInfo.id), "ch" -> strP("E"),
        "op" -> strP("GrantAck"), "param" -> nullP, "cl" -> numP(eCl), "src" -> numP(eSrc),
        "sink" -> numP(eSink), "addr" -> hexP(eAddr), "size" -> nullP, "denied" -> nullP)))
    }
  }
}

// Add to a chip's config. `names` decides which edges are logged (by receiving class) and how
// they are named; `links` lists the chip-to-chip serial-TL links as (chipA, portA, chipB, portB),
// the same tuples as the WithMultiChipSerialTL fragments of the system config.
class WithTLMultiChipMessageLog(
  names: Map[String, String] = TLMultiChipMessageLog.defaultNames,
  links: Seq[(Int, Int, Int, Int)] = Nil,
  printData: Boolean = false
) extends Config((site, here, up) => {
  case TLMonitorBuilder => {
    val previous = up(TLMonitorBuilder)
    (args: TLMonitorArgs) => TLMultiChipMessageLog.edgeInfo(args.edge, names, links) match {
      case Some(info) => new TLMultiChipLoggingMonitor(args, info, printData)
      case None       => previous(args)
    }
  }
})