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
            publicUrl = normalizePublicUrl(env["PDSL_PUBLIC_URL"]),
            adminUsername = env["PDSL_ADMIN_USERNAME"]?.takeIf { it.isNotBlank() },
            adminPassword = env["PDSL_ADMIN_PASSWORD"]?.takeIf { it.isNotBlank() },
            defaultServerName = env["PDSL_SERVER_NAME"] ?: "Biblioteca PDSL",
            trustProxy = env["PDSL_TRUST_PROXY"]?.lowercase() in setOf("1", "true", "yes"),
        )

        /**
         * PDSL_PUBLIC_URL vira o `api` da descoberta, que a SPEC 2 exige absoluto. Sem esquema
         * (ex.: "livros.casa.net"), os clientes o tratariam como caminho relativo; por isso
         * assumimos https://, que é o caso de quem define um endereço público. Valores sem
         * host ou com outro esquema impedem a subida com uma mensagem clara.
         */
        fun normalizePublicUrl(raw: String?): String? {
            val value = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return null
            val withScheme = (if (Regex("^[A-Za-z][A-Za-z0-9+.-]*://").containsMatchIn(value)) value else "https://$value").trimEnd('/')
            val uri = try {
                java.net.URI(withScheme)
            } catch (e: java.net.URISyntaxException) {
                throw IllegalArgumentException("PDSL_PUBLIC_URL inválido ($raw): ${e.reason}. Use algo como https://livros.minhacasa.net")
            }
            require(uri.scheme?.lowercase() in setOf("http", "https")) {
                "PDSL_PUBLIC_URL deve começar com http:// ou https:// (recebido: $raw)."
            }
            require(!uri.host.isNullOrEmpty()) { "PDSL_PUBLIC_URL sem nome de servidor (recebido: $raw)." }
            require(uri.rawQuery == null && uri.rawFragment == null) { "PDSL_PUBLIC_URL não pode ter ? nem # (recebido: $raw)." }
            return withScheme
        }
    }
}
