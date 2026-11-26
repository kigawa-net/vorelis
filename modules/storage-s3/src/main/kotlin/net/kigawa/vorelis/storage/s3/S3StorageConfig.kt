package net.kigawa.vorelis.storage.s3

data class S3StorageConfig(
    val bucket: String,
    val region: String,
    val endpoint: String? = null,
    val forcePathStyle: Boolean = endpoint != null,
) {
    init {
        require(bucket.isNotBlank()) { "S3 bucket is required" }
        require(region.isNotBlank()) { "S3 region is required" }
    }

    companion object {
        fun fromEnvironment(env: Map<String, String> = System.getenv()): S3StorageConfig =
            S3StorageConfig(
                bucket = requireNotNull(env["VORELIS_S3_BUCKET"]) { "VORELIS_S3_BUCKET is required" },
                region = requireNotNull(env["VORELIS_S3_REGION"] ?: env["AWS_REGION"]) {
                    "VORELIS_S3_REGION or AWS_REGION is required"
                },
                endpoint = env["VORELIS_S3_ENDPOINT"],
            )
    }
}
