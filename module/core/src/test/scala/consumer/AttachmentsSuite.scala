package consumer

import cats.Id
import cats.arrow.FunctionK
import munit.CatsEffectSuite
import cats.effect.IO
import org.typelevel.vault.{Key, Vault}
import org.typelevel.log4cats.experimental.{Level, LogOptions, Logger, RecordWriter}

final class AttachmentsSuite extends CatsEffectSuite {
  test("mapK forwards request metadata and the original lazy callback") {
    Key.newKey[IO, Object].map { key =>
      val value                       = new Object
      val options                     = LogOptions(Some("alert"), Vault.empty.insert(key, value))
      var seen                        = Option.empty[LogOptions]
      var callbacks                   = 0
      val write: RecordWriter => Unit = _ => callbacks += 1
      var seenWriter                  = Option.empty[RecordWriter => Unit]
      val logger = new Logger[Id] {
        def log(level: Level, metadata: LogOptions, callback: RecordWriter => Unit): Unit = {
          seen = Some(metadata)
          seenWriter = Some(callback)
        }
      }
      logger.mapK(FunctionK.id[Id]).log(Level.Error, options, write)
      assertEquals(seen, Some(options))
      assert(seenWriter.exists(_ eq write))
      assertEquals(callbacks, 0)
      logger.log(Level.Info, LogOptions(), write)
      assertEquals(seen.map(_.eventName), Some(None))
      assertEquals(seen.flatMap(_.attachments.lookup(key)), None)
    }
  }
}
