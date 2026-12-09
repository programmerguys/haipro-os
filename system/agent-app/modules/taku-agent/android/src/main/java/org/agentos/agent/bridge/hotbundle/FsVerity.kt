package org.agentos.agent.bridge.hotbundle

import java.io.File

/**
 * Kernel read-only sealing of a staged bundle. Once fs-verity is on, every page read is checked against
 * a Merkle tree and the file can never be opened for writing again, so a launch may trust the recorded
 * digest instead of re-hashing the whole bundle. The file stays a regular on-disk file that React Native
 * maps directly; nothing here (or anywhere in the hot-bundle path) uses memfd, whose anonymous files
 * cannot carry fs-verity.
 */
interface FsVerity {
  /** Seals [file] (closed, app-private) and returns its fs-verity digest, or null with a logged reason. */
  fun enable(file: File): String?

  /** The digest of an already sealed file, or null when the file is not sealed / unsupported. */
  fun digest(file: File): String?

  object Unsupported : FsVerity {
    override fun enable(file: File): String? = null
    override fun digest(file: File): String? = null
  }
}
