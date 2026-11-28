package consumer

import munit.FunSuite
import org.typelevel.log4cats.experimental.{Body, Field}
import org.typelevel.log4cats.experimental.encoding.{Encoder, ValueEncoding}
import org.typelevel.log4cats.experimental.value.Value

final class EncoderResolutionSuite extends FunSuite {
  private trait Parent
  private final class Child extends Parent

  private def textEncoder[A](text: String): Encoder[A] = new Encoder[A] {
    def encode[V](value: A)(out: ValueEncoding[V]): V = out.text(text)
  }

  test("same-scope parent and child encoders are selected by the requested type") {
    implicit val parentEncoder: Encoder[Parent] = textEncoder("parent")
    implicit val childEncoder: Encoder[Child]   = textEncoder("child")
    val child                                   = new Child
    assertEquals(Encoder[Child].encode(child)(ValueEncoding.value), Value.Text("child"))
    assertEquals(Encoder[Parent].encode(child)(ValueEncoding.value), Value.Text("parent"))
    assertEquals(Body(child).encode(ValueEncoding.value), Value.Text("child"))
    assertEquals(Field("child", child).encode(ValueEncoding.value), Value.Text("child"))
  }

  test("a local Any encoder does not shadow built-ins or their container encoders") {
    implicit val anyEncoder: Encoder[Any] = textEncoder("fallback")
    assertEquals(Encoder[Any].encode("value")(ValueEncoding.value), Value.Text("fallback"))
    assertEquals(Encoder[String].encode("value")(ValueEncoding.value), Value.Text("value"))
    assertEquals(Encoder[Int].encode(42)(ValueEncoding.value), Value.Int64(42))
    assertEquals(Encoder[Option[String]].encode(Some("value"))(ValueEncoding.value), Value.Text("value"))
    assertEquals(
      Encoder[List[String]].encode(List("value"))(ValueEncoding.value),
      Value.Arr(Vector(Value.Text("value")))
    )
    assertEquals(
      Encoder[Map[String, Int]].encode(Map("value" -> 42))(ValueEncoding.value),
      Value.Obj(Map("value" -> Value.Int64(42)))
    )
    assertEquals(Body("value").encode(ValueEncoding.value), Value.Text("value"))
    assertEquals(Field("value", 42).encode(ValueEncoding.value), Value.Int64(42))
  }

  test("an exact local encoder can still override its companion instance") {
    implicit val customString: Encoder[String] = textEncoder("custom")
    assertEquals(Encoder[String].encode("value")(ValueEncoding.value), Value.Text("custom"))
    assertEquals(Field("value", "text").encode(ValueEncoding.value), Value.Text("custom"))
  }

  test("contramap explicitly reuses a parent encoder for a child type") {
    val parentEncoder: Encoder[Parent]        = textEncoder("parent")
    implicit val childEncoder: Encoder[Child] = parentEncoder.contramap[Child](child => child)
    assertEquals(Body(new Child).encode(ValueEncoding.value), Value.Text("parent"))
  }

  test("parent encoders are neither assignable to child encoders nor implicit child instances") {
    assert(compileErrors("""
      import org.typelevel.log4cats.experimental.encoding.{Encoder, ValueEncoding}
      trait Parent
      final class Child extends Parent
      val parentEncoder: Encoder[Parent] = new Encoder[Parent] {
        def encode[V](value: Parent)(out: ValueEncoding[V]): V = out.text("parent")
      }
      val childEncoder: Encoder[Child] = parentEncoder
    """).nonEmpty)
    assert(compileErrors("""
      import org.typelevel.log4cats.experimental.encoding.{Encoder, ValueEncoding}
      trait Parent
      final class Child extends Parent
      implicit val parentEncoder: Encoder[Parent] = new Encoder[Parent] {
        def encode[V](value: Parent)(out: ValueEncoding[V]): V = out.text("parent")
      }
      Encoder[Child]
    """).nonEmpty)
  }
}
