// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation

import io.kotest.core.spec.style.StringSpec
import io.kotest.engine.spec.tempdir
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.string.shouldContain
import org.eclipse.jgit.storage.file.FileRepositoryBuilder
import java.io.File
import java.util.concurrent.TimeUnit

/** The temporary files of a test task lie under its own `build/`: see this module's build file. */
object OwnTemporaryFiles {
    /** For a process that a spec starts; it does not take this over by itself. */
    val option: String get() = "-Djava.io.tmpdir=${System.getProperty("java.io.tmpdir")}"
}

/** Runs in both tiers. */
class OwnTemporaryFilesSpec :
    StringSpec({
        val folder = tempdir()

        "temporary files lie under the module's build folder" {
            folder.path shouldContain
                "${File.separator}services${File.separator}automation${File.separator}build${File.separator}"
        }

        "a folder there that is no repository does not find the one of this checkout" {
            for (place in listOf(folder, folder.parentFile)) {
                FileRepositoryBuilder().readEnvironment().findGitDir(place).gitDir shouldBe null
                val git =
                    ProcessBuilder(
                        "git",
                        "rev-parse",
                        "--git-dir",
                    ).directory(place).redirectErrorStream(true).start()
                git.waitFor(30, TimeUnit.SECONDS) shouldBe true
                git.exitValue() shouldNotBe 0
            }
        }
    })
