/*
 * Copyright 2026 Silo contributors
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     https://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package com.chrisjenx.silo.metadata.sqlite

import com.chrisjenx.silo.protocol.CacheKey
import com.chrisjenx.silo.testing.TestKeys
import com.chrisjenx.silo.testing.TmpCacheRoot
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.runBlocking
import java.sql.DriverManager

class SqliteTouchFailureSpec : StringSpec({

    // Reads queue touches, and every victim query flushes them first. On a full
    // disk that write fails, and eviction is what frees the space again.
    "victims are still returned when access times cannot be written" {
        TmpCacheRoot.create("silo-touch-fail-").use { dir ->
            val db = dir.resolve("silo.db")
            val index = SqliteMetadataIndex.open(db)
            val key = CacheKey.requireValid(TestKeys.valid(seed = 1))
            runBlocking {
                index.upsert(key, sizeBytes = 10, insertedAtMs = 1000)
                index.flush()
                failAccessTimeWrites(db.toString())

                index.touch(key, 5000)
                index.expiredVictims(olderThanMs = 2000, limit = 10).map { it.key } shouldContainExactly listOf(key)
                index.touch(key, 5000)
                index.lruVictims(limit = 10).map { it.key } shouldContainExactly listOf(key)
                index.touch(key, 5000)
                index.aggregate().entryCount shouldBe 1L
            }
            index.close()
        }
    }

    "a failed access-time write does not lose an upsert from the same flush" {
        TmpCacheRoot.create("silo-touch-fail-upsert-").use { dir ->
            val db = dir.resolve("silo.db")
            val index = SqliteMetadataIndex.open(db)
            val read = CacheKey.requireValid(TestKeys.valid(seed = 1))
            val written = CacheKey.requireValid(TestKeys.valid(seed = 2))
            runBlocking {
                index.upsert(read, sizeBytes = 10, insertedAtMs = 1000)
                index.flush()
                failAccessTimeWrites(db.toString())

                index.touch(read, 5000)
                index.upsert(written, sizeBytes = 20, insertedAtMs = 2000)
                index.aggregate().bytesStored shouldBe 30L
            }
            index.close()
        }
    }
})

private fun failAccessTimeWrites(db: String) {
    DriverManager.getConnection("jdbc:sqlite:$db").use { c ->
        c.createStatement().use {
            it.execute(
                "CREATE TRIGGER fail_touch BEFORE UPDATE OF last_access_ms ON cache_entry " +
                    "BEGIN SELECT RAISE(ABORT, 'disk full'); END",
            )
        }
    }
}
