package org.typelevel.log4cats.experimental

object syntax {
  implicit final class LoggerOps[F[_]](private val underlying: Logger[F]) extends AnyVal {

    /**
      * Prepend static structured defaults inside the lazy record callback.
      * `logger.withFields(first).withFields(second)` uses `second` for duplicate keys.
      * Fields written by the per-call callback override all static field defaults.
      * Rejected callbacks do not write or encode these defaults.
      */
    def withFields(fields: Fields): Logger[F] =
      if (fields.isEmpty) underlying
      else
        new Logger[F] {
          def log(level: Level, options: LogOptions, write: RecordWriter => Unit): F[Unit] =
            underlying.log(
              level,
              options,
              writer => {
                writer.fields(fields)
                write(writer)
              }
            )
        }

    /**
      * Prepend static diagnostic defaults inside the lazy record callback.
      * `logger.withMdc(first).withMdc(second)` uses `second` for duplicate keys.
      * MDC written by the per-call callback overrides all static MDC defaults.
      * These defaults are unavailable to early native acceptance checks;
      * use a ContextSource when acceptance depends on MDC.
      */
    def withMdc(mdc: Mdc): Logger[F] =
      if (mdc.isEmpty) underlying
      else
        new Logger[F] {
          def log(level: Level, options: LogOptions, write: RecordWriter => Unit): F[Unit] =
            underlying.log(
              level,
              options,
              writer => {
                writer.mdc(mdc)
                write(writer)
              }
            )
        }
  }
}
