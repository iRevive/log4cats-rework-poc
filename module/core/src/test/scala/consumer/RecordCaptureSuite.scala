package consumer

import munit.FunSuite
import org.typelevel.log4cats.experimental.{Body, Field, Fields, Mdc, RecordWriter}
import org.typelevel.log4cats.experimental.encoding.{Encoder, ValueEncoding}
import org.typelevel.log4cats.experimental.value.Value

final class RecordCaptureSuite extends FunSuite {
  test("empty capture runs once and supplies empty payload values") {
    var calls  = 0
    val record = RecordWriter.capture(_ => calls += 1)
    assertEquals(calls, 1)
    assert(record.body eq Body.empty)
    assert(record.fields.isEmpty)
    assert(record.mdc.isEmpty)
    assertEquals(record.cause, None)
  }

  test("single and bulk writes resolve collisions independently in each channel") {
    val first = new RuntimeException("first")
    val last  = new RuntimeException("last")
    val record = RecordWriter.capture { writer =>
      writer.body("first")
      writer.body(Body("last"))
      writer.field("id", 1)
      writer.fields(Fields(Field("id", 2), Field("bulk", true)))
      writer.field("id", 3)
      writer.mdc("id", "first")
      writer.mdc(Mdc("id" -> "second", "bulk" -> "kept"))
      writer.mdc("id", "last")
      writer.cause(first)
      writer.cause(last)
    }
    assertEquals(record.body.encode(ValueEncoding.value), Value.Text("last"))
    assertEquals(
      record.fields.encode(ValueEncoding.value),
      Value.Obj(Map("id" -> Value.Int64(3), "bulk" -> Value.Bool(true)))
    )
    assertEquals(record.mdc.values, Map("id" -> "last", "bulk" -> "kept"))
    assertEquals(record.cause, Some(last))
  }

  test("capture defers encoding, retains references, and never encodes overwritten values") {
    final class Mutable(var value: Int)
    var encodes = 0
    implicit val encoder: Encoder[Mutable] = new Encoder[Mutable] {
      def encode[V](value: Mutable)(out: ValueEncoding[V]): V = {
        encodes += 1
        out.int64(value.value.toLong)
      }
    }
    val value = new Mutable(1)
    val record = RecordWriter.capture { writer =>
      writer.body(value)
      writer.field("overwritten", value)
      writer.field("overwritten", "winner")
      writer.field("retained", value)
    }
    assertEquals(encodes, 0)
    value.value = 2
    assertEquals(record.body.encode(ValueEncoding.value), Value.Int64(2))
    assertEquals(
      record.fields.encode(ValueEncoding.value),
      Value.Obj(Map("overwritten" -> Value.Text("winner"), "retained" -> Value.Int64(2)))
    )
    assertEquals(encodes, 2)
  }

  test("all writer methods reject escaped writes after success or failure") {
    def assertSealed(writer: RecordWriter): Unit = {
      intercept[IllegalStateException](writer.body("late"))
      intercept[IllegalStateException](writer.body(Body.empty))
      intercept[IllegalStateException](writer.field("late", true))
      intercept[IllegalStateException](writer.fields(Fields.empty))
      intercept[IllegalStateException](writer.mdc("late", "value"))
      intercept[IllegalStateException](writer.mdc(Mdc.empty))
      intercept[IllegalStateException](writer.cause(new RuntimeException("late")))
    }
    var escaped: RecordWriter = null
    RecordWriter.capture { writer => escaped = writer }
    assertSealed(escaped)

    val failure = new RuntimeException("callback failed")
    val thrown = intercept[RuntimeException] {
      RecordWriter.capture { writer =>
        escaped = writer
        writer.body("partial")
        throw failure
      }
    }
    assert(thrown eq failure)
    assertSealed(escaped)
  }

  test("capture preserves field, MDC, and cause validation") {
    intercept[IllegalArgumentException](RecordWriter.capture(_.field("", 1)))
    intercept[IllegalArgumentException](RecordWriter.capture(_.mdc("id", null)))
    intercept[IllegalArgumentException](RecordWriter.capture(_.cause(null)))
  }
}
