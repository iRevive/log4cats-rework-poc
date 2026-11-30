package org.typelevel.log4cats.experimental.slf4j

import org.slf4j.Marker
import org.typelevel.log4cats.experimental.{Level, LogOptions, Logger, RecordWriter}

object syntax {
  implicit final class MarkerLoggerOps[F[_]](private val logger: Logger[F]) extends AnyVal {

    /** Per-call metadata; later call options override this marker. The marker is retained by reference. */
    def withMarker(marker: Marker): Logger[F] = new Logger[F] {
      def log(level: Level, options: LogOptions, write: RecordWriter => Unit): F[Unit] =
        logger.log(level, options.copy(attachments = Slf4j.marker(marker) ++ options.attachments), write)
    }
  }
}
