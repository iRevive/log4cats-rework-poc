package org.typelevel.log4cats.experimental.pipeline.internal

import org.typelevel.log4cats.experimental.backend.Delivery
import org.typelevel.log4cats.experimental.{Level, LogOptions, RecordWriter}

private[pipeline] trait RecordPreparer[F[_]] {
  def prepare(level: Level, options: LogOptions)(write: RecordWriter => Unit): F[Delivery[F]]
}
