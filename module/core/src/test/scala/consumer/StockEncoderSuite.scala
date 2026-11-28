package consumer

import java.util.UUID
import munit.FunSuite
import org.typelevel.log4cats.experimental.{Body, Field, Fields}
import org.typelevel.log4cats.experimental.encoding.{Encoder, ValueEncoding}
import org.typelevel.log4cats.experimental.value.Value

final class StockEncoderSuite extends FunSuite {
  private val decimal = BigDecimal(new java.math.BigDecimal("12345678901234567890.123456789012345678901234567890"))
  private val out     = ValueEncoding.value

  test("Scala and Java BigDecimal encoders preserve exact values in bodies and nested fields") {
    assertEquals(Body(decimal).encode(out), Value.Decimal(decimal))
    val javaDecimal = Encoder[java.math.BigDecimal]
      .encode(decimal.bigDecimal)(out)
      .asInstanceOf[Value.Decimal]
      .value
      .bigDecimal
    assertEquals(javaDecimal, decimal.bigDecimal)
    assertEquals(
      Fields(Field("nested", List(decimal, -decimal)), Field("decimal", Option(decimal))).encode(out),
      Value.Obj(
        Map(
          "nested"  -> Value.Arr(Vector(Value.Decimal(decimal), Value.Decimal(-decimal))),
          "decimal" -> Value.Decimal(decimal)
        )
      )
    )
    val tiny = BigDecimal("1E-1000")
    assertEquals(Encoder[BigDecimal].encode(tiny)(out), Value.Decimal(tiny))
  }

  test("UUID encodes as its standard string, including inside containers") {
    val uuid = UUID.fromString("01234567-89ab-cdef-0123-456789abcdef")
    assertEquals(Encoder[UUID].encode(uuid)(out), Value.Text(uuid.toString))
    assertEquals(Encoder[Option[UUID]].encode(Some(uuid))(out), Value.Text(uuid.toString))
  }
}
