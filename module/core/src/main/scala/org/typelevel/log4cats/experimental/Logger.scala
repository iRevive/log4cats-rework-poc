package org.typelevel.log4cats.experimental

import cats.~>

trait Logger[F[_]] extends LoggerMacro[F] {
  def log(level: Level, options: LogOptions, write: RecordWriter => Unit): F[Unit]

  final def mapK[G[_]](fk: F ~> G): Logger[G] = {
    val underlying = this
    new Logger[G] {
      def log(level: Level, options: LogOptions, write: RecordWriter => Unit): G[Unit] =
        fk(underlying.log(level, options, write))
    }
  }

}
