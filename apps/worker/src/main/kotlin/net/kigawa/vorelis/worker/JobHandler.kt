package net.kigawa.vorelis.worker

import net.kigawa.vorelis.persistence.Job

interface JobHandler {
    val type: String
    suspend fun handle(job: Job)
}

class InvalidJobPayloadException : Exception("Invalid job payload")
