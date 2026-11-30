package dev.wildware.feed.server.media

import kotlinx.coroutines.runBlocking
import kotlin.test.assertTrue

/**
 * Makes the test bucket before a test class touches it. Every class that uses the bucket calls
 * this first, whatever order the classes run in: SeaweedFS takes an object put into a bucket that
 * was never made, leaves a half-made bucket behind, and then answers NoSuchBucket to everything,
 * even after a later create says the bucket "already exists".
 */
object S3TestBucket {
    @Volatile private var made = false

    @Synchronized
    fun ensure(client: S3Client, bucket: String) {
        if (made) return
        runBlocking {
            client.send("PUT", "/$bucket").use {
                val body = String(it.body.readAllBytes())
                // A rerun finds it there: AWS and MinIO say "owned by you", SeaweedFS says "already exists".
                val there = "BucketAlreadyOwnedByYou" in body || "BucketAlreadyExists" in body
                assertTrue(it.status == 200 || there, "create bucket: ${it.status}")
            }
        }
        made = true
    }
}
