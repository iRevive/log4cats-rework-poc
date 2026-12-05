package org.typelevel.log4cats.experimental

/**
  * Unencoded payload from RecordWriter.capture. Domain values and the cause are retained by
  * reference; ambient context and metadata are not included.
  */
final class Record private[experimental] (
    val body: Body,
    val fields: Fields,
    val mdc: Mdc,
    val cause: Option[Throwable]
)
