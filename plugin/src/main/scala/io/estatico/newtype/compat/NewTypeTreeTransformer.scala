package io.estatico.newtype.compat

import dotty.tools.dotc.ast.{untpd, Trees}
import dotty.tools.dotc.ast.untpd.*
import dotty.tools.dotc.core.Contexts.Context
import dotty.tools.dotc.core.Constants.Constant
import dotty.tools.dotc.core.Decorators.*
import dotty.tools.dotc.core.Flags.*
import dotty.tools.dotc.core.Names.*
import dotty.tools.dotc.core.StdNames.*
import dotty.tools.dotc.parsing.Parsers
import dotty.tools.dotc.util.SourceFile

import scala.collection.mutable.ListBuffer

private val AnsiColorRegex = "\u001b\\[[0-9;]*m".r

class NewTypeTreeTransformer extends UntypedTreeMap:

  /** Transform a list of statements, expanding @newtype/@newsubtype classes. */
  private def transformStats(stats: List[Tree])(using Context): List[Tree] =
    val statsList = stats.toIndexedSeq
    // Pre-scan: for each @newtype TypeDef, find a ModuleDef anywhere later in the same
    // statement list whose term-name matches. Macro paradise on Scala 2 finds companions via the
    // typer's symbol lookup, which works regardless of intervening `type`/`val` decls. We need to
    // emulate that here — using only the immediately-next stat is too narrow for codebases that
    // place companion objects after `type` aliases (a common idiom inside `package object`s).
    val consumedCompanion = scala.collection.mutable.Set.empty[Int]
    val companionForNewtype = scala.collection.mutable.Map.empty[Int, Int]
    for i <- statsList.indices do
      statsList(i) match
        case td: TypeDef if td.rhs.isInstanceOf[Template] && findNewTypeAnnotation(td).isDefined =>
          val target = td.name.toTermName
          var j = i + 1
          var found = -1
          while j < statsList.length && found < 0 do
            statsList(j) match
              case md: ModuleDef if md.name == target && !consumedCompanion(j) =>
                found = j
              case _ =>
            j += 1
          // Fallback: search backward. Scala 2's macro paradise resolves companions via symbol
          // lookup, which is order-independent — so a companion declared *before* the @newtype
          // class (a common idiom when the companion holds the type alias used by the param,
          // e.g. `object Page { type PageType = Long }; @newtype case class Page(value: Page.PageType)`)
          // must be merged too. Without this, the original companion is left in place AND the
          // plugin synthesizes a second one with the same name, causing a duplicate-definition error.
          if found < 0 then
            var k = i - 1
            while k >= 0 && found < 0 do
              statsList(k) match
                case md: ModuleDef if md.name == target && !consumedCompanion(k) =>
                  found = k
                case _ =>
              k -= 1
          if found >= 0 then
            companionForNewtype(i) = found
            consumedCompanion += found
        case _ =>

    val result = ListBuffer.empty[Tree]
    var i = 0
    while i < statsList.length do
      if consumedCompanion(i) then i += 1
      else
        statsList(i) match
          case td: TypeDef if td.rhs.isInstanceOf[Template] =>
            findNewTypeAnnotation(td) match
              case Some((annotation, isSubtype)) =>
                val params = AnnotationParams.extract(annotation, isSubtype)
                val companionOpt = companionForNewtype
                  .get(i)
                  .map(j => statsList(j).asInstanceOf[ModuleDef])
                val expanded = expandNewType(td, companionOpt, params)
                result ++= expanded
              case None =>
                result += transform(statsList(i))
          case _ =>
            result += transform(statsList(i))
        i += 1
    result.toList

  /** Find @newtype or @newsubtype annotation on a TypeDef. */
  private def findNewTypeAnnotation(td: TypeDef)(using Context): Option[(Tree, Boolean)] =
    td.mods.annotations.flatMap { ann =>
      AnnotationParams.isNewTypeAnnotation(ann).map(isSubtype => (ann, isSubtype))
    }.headOption

  /** Expand a @newtype/@newsubtype class into a type alias + companion object. */
  private def expandNewType(
      td: TypeDef,
      companionOpt: Option[ModuleDef],
      params: NewTypeParams
  )(using Context): List[Tree] =
    val name = td.name
    val nameStr = name.toString
    val termNameStr = nameStr

    val tmpl = td.rhs.asInstanceOf[Template]
    val constr = tmpl.constr

    // Extract type parameters from the class
    val tparams: List[TypeDef] = constr.leadingTypeParams
    val tparamNames = tparams.map(_.name.toString)

    // Extract constructor parameters — must be exactly one parameter list with one param
    val vparamss = constr.trailingParamss
    val (reprNameStr, reprTpt, reprTypeStr, isPrivate) = vparamss match
      case List(List(vd: ValDef)) =>
        val priv = vd.mods.is(Private) || vd.mods.is(Protected)
        (vd.name.toString, vd.tpt, plain(vd.tpt), priv)
      case _ =>
        throw new IllegalArgumentException(
          s"@${if params.isSubtype then "newsubtype" else "newtype"} $nameStr must have exactly one parameter"
        )

    // Extract instance methods from the class body (excluding constructor)
    val instanceMethods = tmpl.body.collect {
      case dd: DefDef if dd.name != nme.CONSTRUCTOR => dd
      case vd: ValDef                               => vd
    }

    // Type-parameter clauses, printed from the parameter trees (see `tparamStr`):
    //   tparamsDecl     [+A <: X, F[_]]  for the generated types: variance kept
    //   tparamsDeclDef  [A <: X, F[_]]   for the generated methods and the Ops class, where a variance
    //                                    annotation is not allowed; the bounds must stay, or `Type[A]`
    //                                    in their signatures does not conform to them
    def tparamsClause(variance: Boolean): String =
      if tparams.isEmpty then "" else tparams.map(tparamStr(_, variance, wildcard = false)).mkString("[", ", ", "]")
    val tparamsDecl = tparamsClause(variance = true)
    val tparamsDeclDef = tparamsClause(variance = false)
    // The same parameters without the surrounding brackets, to put next to another type parameter
    val tparamsDefList = tparamsDeclDef.stripPrefix("[").stripSuffix("]")
    val tparamsRef = if tparams.isEmpty then "" else s"[${tparamNames.mkString(", ")}]"
    val reprTypeRef = if tparams.isEmpty then "Repr" else s"Repr$tparamsRef"

    // Build the base type
    val baseType = if params.isSubtype then reprTypeRef
    else s"Any { type $nameStr$$newtype }"

    // Build Ops class for accessor or instance methods
    // The Ops class is generated with the accessor only: the user's instance methods are appended to
    // it as trees after parsing (see `addInstanceMethods`), they are never printed.
    val hasOpsMethods = instanceMethods.nonEmpty && params.optimizeOps
    val opsCode = if (hasOpsMethods || !isPrivate) && params.optimizeOps then
      s"""
         |  implicit class Ops$$$$newtype$tparamsDeclDef(val $$this$$: Type$tparamsRef) {
         |    def $reprNameStr: $reprTypeStr = $$this$$.asInstanceOf[$reprTypeStr]
         |  }""".stripMargin
    else ""

    // Build unapply
    val unapplyCode = if params.unapply then
      s"""
         |  def unapply$tparamsDeclDef(x: Type$tparamsRef): Some[$reprTypeRef] = Some(x.asInstanceOf[$reprTypeRef])""".stripMargin
    else ""

    // Build deriving
    val derivingCode = if tparams.isEmpty then
      s"  def deriving[TC[_]](implicit ev: TC[Repr]): TC[Type] = ev.asInstanceOf[TC[Type]]"
    else {
      // TC first, as in io.estatico newtype: callers write `X.deriving[Show, A]`
      s"  def deriving[TC[_], $tparamsDefList](implicit ev: TC[Repr$tparamsRef]): TC[Type$tparamsRef] = ev.asInstanceOf[TC[Type$tparamsRef]]"
    }

    // Build derivingK: TC takes a type constructor of the newtype's own shape, i.e. its type parameters
    // with every name replaced by `_` and the bounds kept (`TC[_[_ <: X, _]]`), as in io.estatico newtype.
    // A bound that mentions one of the newtype's type parameters cannot be written with `_`, so such a
    // newtype gets no derivingK.
    val boundsMentionTparams =
      val names = tparams.map(_.name).toSet[Name]
      val mentions = new UntypedDeepFolder[Boolean]((found, tree) =>
        found || (tree match
          case Ident(name) => names(name)
          case _           => false)
      )
      tparams.exists(tp => mentions(false, tp.rhs))
    val derivingKCode = if tparams.nonEmpty && !boundsMentionTparams then
      val shape = tparams.map(tparamStr(_, variance = false, wildcard = true)).mkString(", ")
      s"""
         |  def derivingK[TC[_[$shape]]](implicit ev: TC[Repr]): TC[Type] = ev.asInstanceOf[TC[Type]]""".stripMargin
    else ""

    // Coercible implicits: for parameterized types, use def with type params
    val C = "_root_.io.estatico.newtype.Coercible"
    val coercibleImplicits = if tparams.isEmpty then
      s"""  implicit val unsafeWrap: $C[Repr, Type] = $C.instance[Repr, Type]
         |  implicit val unsafeUnwrap: $C[Type, Repr] = $C.instance[Type, Repr]
         |  implicit def unsafeWrapM[M[_]]: $C[M[Repr], M[Type]] = $C.instance[M[Repr], M[Type]]
         |  implicit def unsafeUnwrapM[M[_]]: $C[M[Type], M[Repr]] = $C.instance[M[Type], M[Repr]]
         |  implicit val cannotWrapArrayAmbiguous1: $C[Array[Repr], Array[Type]] = $C.instance[Array[Repr], Array[Type]]
         |  implicit val cannotWrapArrayAmbiguous2: $C[Array[Repr], Array[Type]] = $C.instance[Array[Repr], Array[Type]]
         |  implicit val cannotUnwrapArrayAmbiguous1: $C[Array[Type], Array[Repr]] = $C.instance[Array[Type], Array[Repr]]
         |  implicit val cannotUnwrapArrayAmbiguous2: $C[Array[Type], Array[Repr]] = $C.instance[Array[Type], Array[Repr]]""".stripMargin
    else
      // M first, as in io.estatico newtype
      val tpMDecl = s"[M[_], $tparamsDefList]" // e.g. [M[_], A]
      s"""  implicit def unsafeWrap$tparamsDeclDef: $C[Repr$tparamsRef, Type$tparamsRef] = $C.instance[Repr$tparamsRef, Type$tparamsRef]
         |  implicit def unsafeUnwrap$tparamsDeclDef: $C[Type$tparamsRef, Repr$tparamsRef] = $C.instance[Type$tparamsRef, Repr$tparamsRef]
         |  implicit def unsafeWrapM$tpMDecl: $C[M[Repr$tparamsRef], M[Type$tparamsRef]] = $C.instance[M[Repr$tparamsRef], M[Type$tparamsRef]]
         |  implicit def unsafeUnwrapM$tpMDecl: $C[M[Type$tparamsRef], M[Repr$tparamsRef]] = $C.instance[M[Type$tparamsRef], M[Repr$tparamsRef]]
         |  implicit def cannotWrapArrayAmbiguous1$tparamsDeclDef: $C[Array[Repr$tparamsRef], Array[Type$tparamsRef]] = $C.instance[Array[Repr$tparamsRef], Array[Type$tparamsRef]]
         |  implicit def cannotWrapArrayAmbiguous2$tparamsDeclDef: $C[Array[Repr$tparamsRef], Array[Type$tparamsRef]] = $C.instance[Array[Repr$tparamsRef], Array[Type$tparamsRef]]
         |  implicit def cannotUnwrapArrayAmbiguous1$tparamsDeclDef: $C[Array[Type$tparamsRef], Array[Repr$tparamsRef]] = $C.instance[Array[Type$tparamsRef], Array[Repr$tparamsRef]]
         |  implicit def cannotUnwrapArrayAmbiguous2$tparamsDeclDef: $C[Array[Type$tparamsRef], Array[Repr$tparamsRef]] = $C.instance[Array[Type$tparamsRef], Array[Repr$tparamsRef]]""".stripMargin

    // Generate the source code
    val source =
      s"""
         |type $nameStr$tparamsDecl = $nameStr.Type$tparamsRef
         |object $nameStr {
         |  type Repr$tparamsDecl = $reprTypeStr
         |  type Base$tparamsDecl = $baseType
         |  trait Tag$tparamsDecl extends Any
         |  type Type$tparamsDecl <: Base$tparamsRef & Tag$tparamsRef
         |
         |  def apply$tparamsDeclDef($reprNameStr: $reprTypeStr): Type$tparamsRef = $reprNameStr.asInstanceOf[Type$tparamsRef]
         |$unapplyCode
         |$coercibleImplicits
         |$opsCode
         |$derivingCode
         |$derivingKCode
         |}""".stripMargin

    if params.debug then
      println(
        s"[newtype-compat] Generated source for @${if params.isSubtype then "newsubtype" else "newtype"} $nameStr:"
      )
      source.linesIterator.foreach(line => println(s"[newtype-compat]   $line"))

    // Parse the generated source code into untyped trees, then splice the companion's body
    // structurally (rather than via tree.show round-trip — which emits the `module` soft keyword
    // for nested objects and produces source that won't reparse).
    val parsed = parseStats(source)
    val stats =
      if hasOpsMethods then addInstanceMethods(parsed, name.toTermName, instanceMethods, reprNameStr, reprTpt)
      else parsed
    companionOpt match
      case None            => stats
      case Some(companion) =>
        val companionTermName = name.toTermName
        stats.map {
          case md: ModuleDef if md.name == companionTermName =>
            // Splice the companion's full Template into the synthesized one. We need to carry
            // over `parents` (e.g. `extends WithGenericSalesforceId[...]`), `derived` (any
            // `derives` clauses), and `self` from the original — the synthesized object only
            // provides default-empty values for those. Body members from both are concatenated.
            val mergedImpl = cpy.Template(md.impl)(
              parents = if companion.impl.parents.nonEmpty then companion.impl.parents else md.impl.parents,
              derived = if companion.impl.derived.nonEmpty then companion.impl.derived else md.impl.derived,
              self = if companion.impl.self != md.impl.self then companion.impl.self else md.impl.self,
              body = md.impl.body ++ companion.impl.body
            )
            untpd.ModuleDef(md.name, mergedImpl).withMods(md.mods).withSpan(md.span)
          case other => other
        }

  private val OpsClassName = "Ops$$newtype"

  /** Append the user's instance methods to the generated `Ops$$newtype` class of the companion `companionName`.
    *
    * The methods are moved as trees. They are not printed and parsed again: `Tree#show` is not a source printer (a
    * `match` or an interpolated string it prints does not parse back, a type-parameter clause with a context bound
    * prints as `Id = : TC`), and a signature assembled by hand would have to copy every part of a method — type
    * parameters with bounds, modifiers, `implicit`/`using` clauses, default arguments, annotations. Moving the tree
    * keeps all of them, and keeps the source positions, so an error in a method body is reported on the user's line.
    */
  private def addInstanceMethods(
      stats: List[Tree],
      companionName: TermName,
      methods: List[Tree],
      reprNameStr: String,
      reprTpt: Tree
  )(using Context): List[Tree] =
    val defs = methods.map {
      case dd: DefDef =>
        cpy.DefDef(dd)(rhs = rewriteBody(dd.rhs, reprNameStr, reprTpt))
      case vd: ValDef =>
        // A `val` in the body becomes a `def`: Ops is created anew by every implicit conversion,
        // so a field in it would be evaluated on every call anyway.
        val mods = vd.mods.withFlags(vd.mods.flags &~ (Lazy | Mutable))
        untpd.DefDef(vd.name, Nil, vd.tpt, rewriteBody(vd.rhs, reprNameStr, reprTpt)).withMods(mods).withSpan(vd.span)
    }
    stats.map {
      case md: ModuleDef if md.name == companionName =>
        val body = md.impl.body.map {
          case ops @ TypeDef(opsName, opsImpl: Template) if opsName.toString == OpsClassName =>
            cpy.TypeDef(ops)(opsName, cpy.Template(opsImpl)(body = opsImpl.body ++ defs))
          case other => other
        }
        untpd.ModuleDef(md.name, cpy.Template(md.impl)(body = body)).withMods(md.mods).withSpan(md.span)
      case other => other
    }

  /** Rewrite method body: replace bare references to the constructor param with `$this$.asInstanceOf[ReprType]`. Done
    * at the tree level — only `Ident(reprName)` is replaced. Member selections like `Select(_, reprName)` (e.g.
    * `Refined.value` when the param is also named `value`) are intentionally left alone.
    */
  private def rewriteBody(body: Tree, reprNameStr: String, reprTpt: Tree)(using Context): Tree =
    val rewriter = new UntypedTreeMap:
      override def transform(tree: Tree)(using Context): Tree = tree match
        case Ident(name) if name.isTermName && name.toString == reprNameStr =>
          TypeApply(Select(Ident(termName("$this$")), nme.asInstanceOf_), List(reprTpt)).withSpan(tree.span)
        case _ => super.transform(tree)
    rewriter.transform(body)

  /** Print a type parameter of the newtype as source, from its tree.
    *
    * @param variance
    *   keep the `+`/`-` of the parameter (for a generated type); without it the parameter fits a method
    * @param wildcard
    *   print `_` instead of the name (for the shape of the newtype as a type constructor)
    *
    * A higher-kinded parameter (`F[_]`, `G[+X <: B]`) is a `LambdaTypeTree` around its bounds; its own parameters are
    * part of its kind and are always printed with their variance.
    */
  private def tparamStr(tp: TypeDef, variance: Boolean, wildcard: Boolean)(using Context): String =
    val varianceStr =
      if !variance then "" else if tp.mods.is(Covariant) then "+" else if tp.mods.is(Contravariant) then "-" else ""
    // the parser names the `_` of `F[_]` `_$1`, `_$2`, ...
    val nameStr = if wildcard || tp.name.toString.startsWith("_$") then "_" else tp.name.toString
    val (ownParams, boundsTree) = tp.rhs match
      case LambdaTypeTree(ps, body) => (ps, body)
      case other                    => (Nil, other)
    val ownParamsStr =
      if ownParams.isEmpty then ""
      else ownParams.map(tparamStr(_, variance = true, wildcard = false)).mkString("[", ", ", "]")
    val boundsStr = boundsTree match
      case TypeBoundsTree(lo, hi, _) =>
        val loStr = if lo.isEmpty then "" else s" >: ${plain(lo)}"
        val hiStr = if hi.isEmpty then "" else s" <: ${plain(hi)}"
        loStr + hiStr
      case _ => ""
    s"$varianceStr$nameStr$ownParamsStr$boundsStr"

  /** Strip ANSI color codes from .show output */
  private def plain(tree: Tree)(using Context): String =
    AnsiColorRegex.replaceAllIn(tree.show, "")

  /** Parse a string of Scala statements into a list of trees. */
  private var counter = new java.util.concurrent.atomic.AtomicLong(0)

  private def parseStats(source: String)(using Context): List[Tree] =
    val virtualSource = SourceFile.virtual(s"<newtype-generated-${counter.incrementAndGet()}>", source)
    val parser = new Parsers.Parser(virtualSource)
    val tree = parser.parse()
    // The parser returns a PackageDef; extract its stats
    val stats = tree match
      case PackageDef(_, stats) => stats
      case _                    => List(tree)
    // Strip positions to avoid confusing the compiler when trees from virtual sources
    // are inserted into the real source's tree
    stats.map(stripPositions)

  /** Recursively strip source positions from all trees to avoid position conflicts. */
  private def stripPositions(tree: Tree)(using Context): Tree =
    import dotty.tools.dotc.util.Spans.NoSpan
    new UntypedTreeMap:
      override def transform(tree: Tree)(using Context): Tree =
        val t = super.transform(tree)
        if t.isEmpty then t else t.withSpan(NoSpan)
    .transform(tree)

  // --- Override tree traversal to handle stats rewriting ---

  override def transform(tree: Tree)(using Context): Tree = tree match
    case PackageDef(pid, stats) =>
      cpy.PackageDef(tree)(transform(pid).asInstanceOf[RefTree], transformStats(stats))
    case Block(stats, expr) =>
      cpy.Block(tree)(transformStats(stats), transform(expr))
    case td @ TypeDef(name, rhs: Template) if !findNewTypeAnnotation(td).isDefined =>
      // Regular class/trait — recurse into body
      val newRhs = cpy.Template(rhs)(
        constr = transformSub(rhs.constr),
        parents = transform(rhs.parents),
        derived = transform(rhs.derived),
        self = transformSub(rhs.self),
        body = transformStats(rhs.body)
      )
      cpy.TypeDef(tree)(name, newRhs)
    case md: ModuleDef =>
      val newImpl = cpy.Template(md.impl)(
        constr = transformSub(md.impl.constr),
        parents = transform(md.impl.parents),
        derived = transform(md.impl.derived),
        self = transformSub(md.impl.self),
        body = transformStats(md.impl.body)
      )
      // Preserve the original modifiers (incl. the package-object marker) — without `withMods`,
      // a `package object` would be reconstructed as a regular `object`, breaking sub-packages
      // and parent-package-object scope inheritance.
      untpd.ModuleDef(md.name, newImpl).withMods(md.mods).withSpan(md.span)
    case _ =>
      super.transform(tree)
