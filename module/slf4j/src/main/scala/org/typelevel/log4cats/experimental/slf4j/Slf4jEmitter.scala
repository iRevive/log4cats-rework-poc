package org.typelevel.log4cats.experimental.slf4j

import org.slf4j.{Logger, MDC, Marker}
import org.slf4j.event.{KeyValuePair, Level => JLevel}
import org.typelevel.log4cats.experimental.{Body, Fields, Level, LogOptions, Mdc, RecordWriter}
import org.typelevel.log4cats.experimental.context.LogContext
import org.typelevel.log4cats.experimental.internal.AccumulatingRecordWriter
import scala.collection.JavaConverters._

private[slf4j] final class Slf4jEmitter(
    native: Logger,
    enablement: Slf4j.Enablement,
    mdcPolicy: Slf4j.MdcPolicy
) {
  def accepts(level: Level, mdc: Mdc = Mdc.empty, marker: Option[Marker] = None): Boolean = enablement match {
    case Slf4j.Enablement.Native => isEnabled(level, marker)
    case Slf4j.Enablement.MdcAware =>
      withMdc(mdc.values)(isEnabled(level, marker))
  }

  private def isEnabled(level: Level, marker: Option[Marker]): Boolean = marker match {
    case None => native.isEnabledForLevel(severity(level))
    case Some(value) =>
      level match {
        case Level.Trace               => native.isTraceEnabled(value)
        case Level.Debug               => native.isDebugEnabled(value)
        case Level.Info                => native.isInfoEnabled(value)
        case Level.Warn                => native.isWarnEnabled(value)
        case Level.Error | Level.Fatal => native.isErrorEnabled(value)
      }
  }

  def log(context: LogContext, level: Level, options: LogOptions, write: RecordWriter => Unit): Unit = {
    val marker = Slf4j.markerFrom(options.attachments)
    if (accepts(level, context.mdc, marker)) {
      val record = AccumulatingRecordWriter.capture(write)
      prepare(
        level,
        options.eventName,
        record.body,
        context.fields ++ record.fields,
        record.cause,
        context.mdc ++ record.mdc,
        marker
      )()
    }
  }

  def prepare(
      level: Level,
      eventName: Option[String],
      body: Body,
      fields: Fields,
      cause: Option[Throwable],
      mdc: Mdc,
      marker: Option[Marker] = None
  ): () => Unit = {
    val message = renderBody(body.encode(Slf4jEncoding.native))
    val encoded = encodeFields(fields, eventName)
    () => emitPrepared(level, eventName, message, encoded, cause, mdc, marker)
  }

  private def encodeFields(fields: Fields, eventName: Option[String]): Vector[KeyValuePair] = {
    val values   = Vector.newBuilder[KeyValuePair]
    val selected = eventName.fold(fields)(_ => fields.filterNames(_ != "event.name"))
    selected.writeTo(
      Slf4jEncoding.native,
      new org.typelevel.log4cats.experimental.encoding.FieldSink[AnyRef] {
        def put(name: String, value: AnyRef): Unit = {
          values += new KeyValuePair(name, value)
          ()
        }
      }
    )
    values.result()
  }

  def emitEncoded(
      level: Level,
      eventName: Option[String],
      body: AnyRef,
      fields: AnyRef,
      cause: Option[Throwable],
      mdc: Mdc,
      marker: Option[Marker] = None
  ): Unit = {
    val values = fields match {
      case values: java.util.Map[_, _] =>
        values.asScala.iterator.map { case (name, value) =>
          new KeyValuePair(name.asInstanceOf[String], value)
        }.toVector
      case _ => throw new IllegalArgumentException("encoded SLF4J fields must be an object")
    }
    val selected = if (eventName.isDefined) values.filterNot(_.key == "event.name") else values
    emitPrepared(level, eventName, renderBody(body), selected, cause, mdc, marker)
  }

  private def emitPrepared(
      level: Level,
      eventName: Option[String],
      message: String,
      fields: Vector[KeyValuePair],
      cause: Option[Throwable],
      mdc: Mdc,
      marker: Option[Marker] = None
  ): Unit =
    withMdc(mdc.values) {
      // Builders and MDC installation stay within one synchronous emission, including replay.
      // atLevel performs a marker-free check and could discard marker-accepted events.
      if (marker.isEmpty || isEnabled(level, marker)) {
        val builder = (if (marker.isDefined) native.makeLoggingEventBuilder(severity(level))
                       else native.atLevel(severity(level))).setMessage(message)
        marker.foreach(value => builder.addMarker(value))
        fields.foreach(field => builder.addKeyValue(field.key, field.value))
        eventName.foreach(name => builder.addKeyValue("event.name", name))
        cause.foreach(error => builder.setCause(error))
        builder.log()
      }
    }

  private def withMdc[A](fields: Map[String, String])(use: => A): A = {
    val previous = MDC.getCopyOfContextMap
    try {
      mdcPolicy match {
        case Slf4j.MdcPolicy.Isolate => MDC.setContextMap(fields.asJava)
        case Slf4j.MdcPolicy.Overlay => fields.foreach { case (key, value) => MDC.put(key, value) }
      }
      use
    } finally
      if (previous == null) MDC.clear() else MDC.setContextMap(previous)
  }

  private def renderBody(value: AnyRef): String = if (value == null) "" else value.toString

  private def severity(level: Level): JLevel = level match {
    case Level.Trace               => JLevel.TRACE
    case Level.Debug               => JLevel.DEBUG
    case Level.Info                => JLevel.INFO
    case Level.Warn                => JLevel.WARN
    case Level.Error | Level.Fatal => JLevel.ERROR
  }
}
