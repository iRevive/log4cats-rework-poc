package org.typelevel.log4cats.experimental

import org.typelevel.log4cats.experimental.encoding.Encoder
import org.typelevel.log4cats.experimental.internal.AccumulatingRecordWriter

trait RecordWriter {

  def body[A](value: A)(implicit encoder: Encoder[A]): Unit
  def body(value: Body): Unit
  def field[A](name: String, value: A)(implicit encoder: Encoder[A]): Unit
  def fields(value: Fields): Unit

  def mdc(name: String, value: String): Unit
  def mdc(value: Mdc): Unit

  def cause(error: Throwable): Unit
}

object RecordWriter {

  /**
    * Collect write synchronously once, without encoding. Last writes win for body, cause, and
    * duplicate keys within each channel. Missing values are empty, with no cause.
    *
    * Use the writer only within the callback; later writes throw IllegalStateException, including
    * after failure. Callback errors propagate unchanged.
    *
    * Suspend capture in the logging effect after enablement. Ambient context and metadata are
    * handled separately.
    */
  def capture(write: RecordWriter => Unit): Record = AccumulatingRecordWriter.capture(write)
}
