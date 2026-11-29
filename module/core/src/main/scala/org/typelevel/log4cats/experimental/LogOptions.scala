package org.typelevel.log4cats.experimental

import org.typelevel.vault.Vault

/** Metadata available before the lazy writer callback runs. Attachment values are retained by reference. */
final case class LogOptions(
    eventName: Option[String] = None,
    attachments: Vault = Vault.empty
)
