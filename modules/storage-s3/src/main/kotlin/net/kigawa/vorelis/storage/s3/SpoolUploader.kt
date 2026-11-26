package net.kigawa.vorelis.storage.s3

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import net.kigawa.vorelis.storage.api.ObjectKey
import net.kigawa.vorelis.storage.local.LocalSpool

data class SpoolUploadResult(val uploaded: Int, val failures: Map<ObjectKey, Exception>)

class SpoolUploader(private val spool: LocalSpool, private val storage: S3SegmentStorage) {
    suspend fun uploadPending(): SpoolUploadResult = withContext(Dispatchers.IO) {
        var uploaded = 0
        val failures = mutableMapOf<ObjectKey, Exception>()
        for ((key) in spool.list()) {
            ensureActive()
            try {
                storage.putIfAbsent(key, spool.read(key))
                spool.delete(key)
                uploaded++
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                failures[key] = failure
            }
        }
        SpoolUploadResult(uploaded, failures.toMap())
    }
}
