package dev.pdsl.server

import java.io.File

data class Config(
    val port: Int,
    val dataDir: File,
    val importDir: File?,
    /** Public base URL, e.g. https://livros.minhacasa.net. Null = derive from each request. */
    val publicUrl: String?,
    val adminUsername: String?,
    val adminPassword: String?,
    val defaultServerName: String,
    val trustProxy: Boolean,
) {
    val dbFile get() = File(dataDir, "pdsl.db")
    val libraryDir get() = File(dataDir, "library")
    val coversDir get() = File(dataDir, "covers")
    val tmpDir get() = File(dataDir, "tmp")

    companion object {
        fun fromEnv(env: Map<String, String> = System.getenv()): Config = Config(
            port = env["PDSL_PORT"]?.toIntOrNull() ?: 8080,
            dataDir = File(env["PDSL_DATA_DIR"] ?: "./data"),
            importDir = env["PDSL_IMPORT_DIR"]?.takeIf { it.isNotBlank() }?.let(::File),
            publicUrl = env["PDSL_PUBLIC_URL"]?.trim()?.trimEnd('/')?.takeIf { it.isNotEmpty() },
            adminUsername = env["PDSL_ADMIN_USERNAME"]?.takeIf { it.isNotBlank() },
            adminPassword = env["PDSL_ADMIN_PASSWORD"]?.takeIf { it.isNotBlank() },
            defaultServerName = env["PDSL_SERVER_NAME"] ?: "Biblioteca PDSL",
            trustProxy = env["PDSL_TRUST_PROXY"]?.lowercase() in setOf("1", "true", "yes"),
        )
    }
}
