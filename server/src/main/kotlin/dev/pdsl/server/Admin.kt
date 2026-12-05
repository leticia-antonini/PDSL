package dev.pdsl.server

import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.plugins.origin
import io.ktor.server.response.respondFile
import io.ktor.server.response.respondRedirect
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.route
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.html.*


/** Returns the logged-in admin, or redirects to login/setup. */
internal suspend fun ApplicationCall.adminOrRedirect(s: Services): AdminContext? {
    if (s.accounts.userCount() == 0) {
        respondRedirect("/admin/setup"); return null
    }
    val id = request.cookies[ADMIN_COOKIE]
    val session = id?.let { s.accounts.adminSession(it) }
    if (session == null || !session.user.isAdmin) {
        respondRedirect("/admin/login"); return null
    }
    return AdminContext(session, id)
}

/** Reads a POST form and checks its CSRF token. Returns null (after responding) when not allowed. */
internal suspend fun ApplicationCall.adminForm(s: Services): Pair<AdminContext, FormData>? {
    val ctx = adminOrRedirect(s) ?: return null
    val form = readForm(s.config.tmpDir)
    if (form["csrf"] != ctx.session.csrf) {
        form.cleanup()
        respondAdmin("Erro", ctx, "", HttpStatusCode.Forbidden) { p { +"Formulário expirado. Volte e tente de novo." } }
        return null
    }
    return ctx to form
}

internal fun parseAuthors(text: String?): List<Author> = text.orEmpty().split(';', '\n').map { it.trim() }.filter { it.isNotEmpty() }.map { raw ->
    val m = Regex("^(.*?)\\s*\\(([^)]+)\\)$").find(raw)
    if (m != null) Author(m.groupValues[1].trim(), m.groupValues[2].trim()) else Author(raw, "author")
}

internal fun formatAuthors(list: List<Author>) = list.joinToString("; ") { a -> if (a.role == null || a.role == "author") a.name else "${a.name} (${a.role})" }

/** One identifier per line, "scheme:value", normalized and validated (spec 4.10). Throws with all problems found. */
internal fun parseIdentifiers(text: String?): List<Identifier> {
    val results = text.orEmpty().lines().map { it.trim() }.filter { it.isNotEmpty() }.map { Identifiers.parse(it) }
    val errors = results.mapNotNull { it.exceptionOrNull()?.message }
    if (errors.isNotEmpty()) throw IllegalArgumentException("Identificador inválido: " + errors.joinToString("; "))
    return results.map { it.getOrThrow() }.distinct()
}

internal fun formatIdentifiers(list: List<Identifier>) = list.joinToString("\n") { "${it.scheme}:${it.value}" }

/** Chapter lines: "page | number | title" (or "href | number | title" for EPUB). */
private fun parseChapters(text: String?, epub: Boolean): List<Chapter> = text.orEmpty().lines().map { it.trim() }.filter { it.isNotEmpty() }.map { line ->
    val cols = line.split('|').map { it.trim() }
    val number = cols.getOrNull(1)?.replace(',', '.')?.toDoubleOrNull()
    val title = cols.getOrNull(2)?.ifEmpty { null }
    if (epub) {
        Chapter(number = number, title = title, href = cols[0].ifEmpty { throw IllegalArgumentException("Capítulo sem href: \"$line\"") })
    } else {
        val page = cols[0].toIntOrNull()?.takeIf { it >= 1 } ?: throw IllegalArgumentException("Página inválida no capítulo: \"$line\"")
        Chapter(number = number, title = title, page = page)
    }
}

private fun formatChapters(list: List<Chapter>?) = list.orEmpty().joinToString("\n") { c ->
    listOf(c.page?.toString() ?: c.href.orEmpty(), formatNumber(c.number), c.title.orEmpty()).joinToString(" | ").trimEnd(' ', '|')
}

private val DIRECTIONS = listOf("ltr" to "Esquerda → direita (ltr)", "rtl" to "Direita → esquerda, mangá (rtl)", "ttb" to "Rolagem vertical, webtoon (ttb)")

fun Route.admin(s: Services) = route("/admin") {
    adminSeries(s)

    // ------------------------------------------------------------ setup / login

    get("/setup") {
        if (s.accounts.userCount() > 0) return@get call.respondRedirect("/admin/login")
        call.respondAdmin("Primeiro acesso", null, "") {
            div("card login") {
                h1 { +"Bem-vinda ao PDSL" }
                p("muted") { +"Crie a conta de administrador. Ela também serve para entrar no app de leitura." }
                form(action = "/admin/setup", method = FormMethod.post) {
                    textField("Usuário", "username", "admin", required = true)
                    textField("Senha (mínimo 8 caracteres)", "password", null, InputType.password, required = true)
                    textField("Nome do servidor", "server_name", s.accounts.serverName)
                    p { button { +"Criar administrador" } }
                }
            }
        }
    }

    post("/setup") {
        if (s.accounts.userCount() > 0) return@post call.respondRedirect("/admin/login")
        val f = call.readForm(s.config.tmpDir)
        try {
            val user = withContext(Dispatchers.IO) { s.accounts.createUser(f["username"].orEmpty(), f["password"].orEmpty(), isAdmin = true) }
            f["server_name"]?.trim()?.takeIf { it.isNotEmpty() }?.let { s.accounts.setSetting("server_name", it) }
            val id = s.accounts.createAdminSession(user)
            call.response.cookies.append(adminCookie(id, call.isHttps(), (Accounts.ADMIN_SESSION_TTL / 1000).toInt()))
            call.redirectWith("/admin", ok = "Administrador criado. Agora adicione publicações.")
        } catch (e: Exception) {
            call.redirectWith("/admin/setup", err = e.message)
        }
    }

    get("/login") {
        if (s.accounts.userCount() == 0) return@get call.respondRedirect("/admin/setup")
        call.respondAdmin("Entrar", null, "") {
            div("card login") {
                h1 { +s.accounts.serverName }
                p("muted") { +"Administração do servidor PDSL" }
                form(action = "/admin/login", method = FormMethod.post) {
                    textField("Usuário", "username", null, required = true)
                    textField("Senha", "password", null, InputType.password, required = true)
                    p { button { +"Entrar" } }
                }
            }
        }
    }

    post("/login") {
        val f = call.readForm(s.config.tmpDir)
        val username = f["username"].orEmpty()
        val keys = arrayOf("ip:" + call.request.origin.remoteHost, "user:" + username.lowercase())
        val wait = s.loginLimiter.retryAfter(*keys)
        if (wait > 0) return@post call.redirectWith("/admin/login", err = "Muitas tentativas. Tente de novo em $wait segundos.")
        val user = withContext(Dispatchers.IO) { s.accounts.checkPassword(username, f["password"].orEmpty()) }
        if (user == null) {
            s.loginLimiter.fail(*keys)
            return@post call.redirectWith("/admin/login", err = "Usuário ou senha incorretos.")
        }
        if (!user.isAdmin) return@post call.redirectWith("/admin/login", err = "Esta conta não é de administrador.")
        s.loginLimiter.success(keys[1])
        val id = s.accounts.createAdminSession(user)
        call.response.cookies.append(adminCookie(id, call.isHttps(), (Accounts.ADMIN_SESSION_TTL / 1000).toInt()))
        call.respondRedirect("/admin")
    }

    post("/logout") {
        val (ctx, _) = call.adminForm(s) ?: return@post
        s.accounts.deleteAdminSession(ctx.sessionId)
        call.response.cookies.append(adminCookie("", call.isHttps(), 0))
        call.respondRedirect("/admin/login")
    }

    // ------------------------------------------------------------ dashboard

    get {
        val ctx = call.adminOrRedirect(s) ?: return@get
        val api = call.baseUrl(s.config)
        call.respondAdmin("Início", ctx, "home") {
            h1 { +s.accounts.serverName }
            div("stats") {
                div("card stat") { div("n") { +s.library.count().toString() }; div("muted") { +"publicações" } }
                div("card stat") { div("n") { +s.accounts.userCount().toString() }; div("muted") { +"usuários" } }
                div("card stat") { div("n") { +s.accounts.allSessions().size.toString() }; div("muted") { +"dispositivos conectados" } }
                div("card stat") { div("n") { +s.events.connectionCount().toString() }; div("muted") { +"conexões em tempo real" } }
            }
            div("card") {
                h2 { +"Conectar um app" }
                p { +"No app de leitura, informe o endereço do servidor: "; code { +api } }
                p("muted small") {
                    +"Documento de descoberta: "; a("$api/.well-known/pdsl") { +"$api/.well-known/pdsl" }
                    +". Registro de contas: "; b { +registrationLabel(s.accounts.registration) }; +"."
                }
            }
            div("row") {
                a("/admin/publications/new", classes = "btn") { +"Adicionar publicação" }
                if (s.config.importDir != null) a("/admin/import", classes = "btn ghost") { +"Importar da pasta" }
            }
        }
    }

    // ------------------------------------------------------------ publications

    get("/publications") {
        val ctx = call.adminOrRedirect(s) ?: return@get
        val q = call.request.queryParameters["q"]
        val pubs = s.library.allForAdmin(q)
        call.respondAdmin("Publicações", ctx, "pubs") {
            div("row") {
                h1 { +"Publicações" }
                span { style = "flex:1" }
                a("/admin/publications/new", classes = "btn") { +"Adicionar" }
            }
            form(action = "/admin/publications", method = FormMethod.get) {
                input(InputType.search, name = "q") { placeholder = "Buscar por título, autor ou série"; value = q.orEmpty() }
            }
            br
            if (pubs.isEmpty()) p("muted") { +"Nenhuma publicação ainda." }
            div("pubs") {
                pubs.forEach { p ->
                    a("/admin/publications/${p.id}", classes = "pub") {
                        if (p.hasCover) img(src = "/admin/covers/${p.id}?thumb=1&v=${p.updatedAt}", alt = "") { attributes["loading"] = "lazy" }
                        else div("nocover") { +"sem capa" }
                        div("t") { +p.title; p.subtitle?.let { +" — $it" } }
                        div("a") { +p.authors.joinToString(", ") { it.name } }
                        div {
                            p.files.map { it.mediaType }.distinct().forEach { span("tag") { +MediaTypes.label(it) } }
                            if (p.readingDirection != "ltr") span("tag") { +p.readingDirection }
                            p.files.count { it.partIndex != null }.takeIf { it > 0 }?.let { span("tag") { +"$it partes" } }
                        }
                    }
                }
            }
        }
    }

    get("/covers/{id}") {
        call.adminOrRedirect(s) ?: return@get
        val f = s.library.coverFile(call.parameters["id"]!!, call.request.queryParameters["thumb"] != null)
        if (!f.exists()) return@get call.respond404()
        call.respondFile(f)
    }

    get("/publications/new") {
        val ctx = call.adminOrRedirect(s) ?: return@get
        call.respondAdmin("Adicionar publicação", ctx, "pubs") {
            h1 { +"Adicionar publicação" }
            div("card") {
                form(action = "/admin/publications/new", method = FormMethod.post, encType = FormEncType.multipartFormData) {
                    csrf(ctx)
                    label { +"Arquivos (EPUB, PDF, CBZ ou CBR)" }
                    input(InputType.file, name = "files") { multiple = true; accept = ".epub,.pdf,.cbz,.cbr"; required = true }
                    label { +"Como os arquivos se relacionam" }
                    div {
                        label("row") { style = "color:inherit"; input(InputType.radio, name = "mode") { value = "alternatives"; checked = true }; +"Uma obra inteira (um arquivo, ou o mesmo conteúdo em formatos diferentes)" }
                        label("row") { style = "color:inherit"; input(InputType.radio, name = "mode") { value = "parts" }; +"Um arquivo por capítulo (ordenados pelo nome do arquivo)" }
                    }
                    textField("Título (opcional; se vazio, vem dos metadados do arquivo)", "title", null)
                    selectField("Direção de leitura", "readingDirection", "", listOf("" to "Detectar pelo arquivo (padrão: esquerda → direita)") + DIRECTIONS)
                    p("muted small") { +"Depois de enviar, você pode corrigir metadados, capítulos e coleções na página da publicação." }
                    p { button { +"Enviar" } }
                }
            }
        }
    }

    post("/publications/new") {
        val (_, f) = call.adminForm(s) ?: return@post
        try {
            val mode = if (f["mode"] == "parts") FileMode.PARTS else FileMode.ALTERNATIVES
            val id = withContext(Dispatchers.IO) {
                s.library.createFromFiles(f.files, mode, f["title"], f["readingDirection"]?.ifEmpty { null })
            }
            call.redirectWith("/admin/publications/$id", ok = "Publicação criada. Confira os metadados.")
        } catch (e: IllegalArgumentException) {
            call.redirectWith("/admin/publications/new", err = e.message)
        } finally {
            f.cleanup()
        }
    }

    get("/publications/{id}") {
        val ctx = call.adminOrRedirect(s) ?: return@get
        val p = s.library.get(call.parameters["id"]!!) ?: return@get call.respond404()
        val cols = s.library.collections()
        val mine = s.library.collectionIdsOf(p.id)
        val allSeries = s.library.allSeries()
        call.respondAdmin(p.title, ctx, "pubs") {
            div("row") {
                a("/admin/publications", classes = "muted") { +"← Publicações" }
            }
            h1 { +p.title }
            div("row") {
                style = "align-items:flex-start;gap:24px"
                div {
                    style = "width:180px"
                    if (p.hasCover) img(src = "/admin/covers/${p.id}?v=${p.updatedAt}", alt = "Capa") { style = "width:180px;border-radius:6px;border:1px solid var(--line)" }
                    else div("muted") { +"Sem capa" }
                    form(action = "/admin/publications/${p.id}/cover", method = FormMethod.post, encType = FormEncType.multipartFormData) {
                        csrf(ctx)
                        label { +"Trocar capa" }
                        input(InputType.file, name = "cover") { accept = "image/*"; required = true }
                        p { button(classes = "ghost") { +"Enviar capa" } }
                    }
                    if (p.customCover) form(action = "/admin/publications/${p.id}/cover/reset", method = FormMethod.post) {
                        csrf(ctx); button(classes = "ghost") { +"Usar capa do arquivo" }
                    }
                }
                div {
                    style = "flex:1;min-width:300px"
                    form(action = "/admin/publications/${p.id}", method = FormMethod.post, classes = "card") {
                        csrf(ctx)
                        div("grid") {
                            div { textField("Título", "title", p.title, required = true) }
                            div { textField("Subtítulo", "subtitle", p.subtitle) }
                        }
                        textField("Autores (separados por ;, papel entre parênteses)", "authors", formatAuthors(p.authors), placeholder = "ex.: Kentaro Miura; Fulano (translator)")
                        div("grid") {
                            div {
                                selectField(
                                    "Série", "series_id", p.seriesId ?: "",
                                    listOf("" to "Sem série") + allSeries.map { it.id to it.name + (it.language?.let { l -> " ($l)" } ?: "") } + listOf("__new__" to "Nova série…"),
                                )
                            }
                            div { textField("Nome da nova série (se escolheu \"Nova série\")", "series_new", null) }
                            div { textField("Posição na série (volume)", "series_position", formatNumber(p.seriesPosition), placeholder = "ex.: 1 ou 10.5") }
                            div { textField("Idioma (BCP 47)", "language", p.language, placeholder = "ex.: pt-BR") }
                            div { textField("Editora", "publisher", p.publisher) }
                            div { textField("Data de publicação", "published", p.published, placeholder = "ex.: 2005-03-01") }
                        }
                        div("grid") {
                            div { selectField("Direção de leitura", "readingDirection", p.readingDirection, DIRECTIONS) }
                            div { selectField("Layout", "layout", p.layout, listOf("reflowable" to "Refluível (EPUB comum)", "fixed" to "Fixo (PDF, quadrinhos)")) }
                        }
                        textArea("Descrição", "description", p.description)
                        textField("Assuntos (separados por vírgula)", "subjects", p.subjects.joinToString(", "))
                        textArea(
                            "Identificadores (um por linha, esquema:valor)", "identifiers", formatIdentifiers(p.identifiers),
                            hint = "Esquemas da edição: isbn, asin, doi, openlibrary, google-books, goodreads, comicvine (4000-N). Os da obra (anilist, mangadex…) ficam na série. Próprios: x-…", rows = 2,
                        )
                        if (cols.isNotEmpty()) {
                            label { +"Coleções" }
                            div("row") {
                                cols.forEach { c ->
                                    label("row") {
                                        style = "color:inherit;margin:0"
                                        input(InputType.checkBox, name = "collections") { value = c.id; checked = c.id in mine }
                                        +c.title
                                    }
                                }
                            }
                        }
                        p { button { +"Salvar metadados" } }
                    }
                }
            }

            h2 { +"Arquivos" }
            p("muted small") {
                +"Partes formam uma sequência de leitura por formato (um arquivo por capítulo). Capítulos dentro de um arquivo: uma linha por capítulo, "
                code { +"página | número | título" }; +" (EPUB: "; code { +"caminho | número | título" }; +")."
            }
            p.files.forEach { f ->
                div("card") {
                    div("row") {
                        b { +MediaTypes.label(f.mediaType) }
                        f.partIndex?.let { span("tag") { +"parte $it" } }
                        span("muted small") { +"${f.originalName} · ${formatSize(f.size)}"; f.pages?.let { +" · $it páginas" }; +" · sha256 ${f.sha256.take(12)}…" }
                    }
                    form(action = "/admin/files/${f.id}", method = FormMethod.post) {
                        csrf(ctx)
                        if (f.partIndex != null) div("grid") {
                            div { textField("Índice da parte", "part_index", f.partIndex.toString(), InputType.number) }
                            div { textField("Número do capítulo", "part_number", formatNumber(f.partNumber)) }
                            div { textField("Título do capítulo", "part_title", f.partTitle) }
                        }
                        details {
                            if (!f.chapters.isNullOrEmpty()) attributes["open"] = "open"
                            summary { +"Capítulos dentro do arquivo (${f.chapters?.size ?: 0})" }
                            textArea("", "chapters_${f.id}", formatChapters(f.chapters), rows = 5)
                        }
                        div("row") {
                            button(classes = "ghost") { +"Salvar arquivo" }
                        }
                    }
                    form(action = "/admin/files/${f.id}/delete", method = FormMethod.post, classes = "inline") {
                        onSubmit = "return confirm('Remover este arquivo? Posições salvas nele passam a usar só a porcentagem.')"
                        csrf(ctx)
                        p { button(classes = "danger") { +"Remover arquivo" } }
                    }
                }
            }
            div("card") {
                h2 { style = "margin-top:0"; +"Adicionar arquivos" }
                form(action = "/admin/publications/${p.id}/files", method = FormMethod.post, encType = FormEncType.multipartFormData) {
                    csrf(ctx)
                    input(InputType.file, name = "files") { multiple = true; accept = ".epub,.pdf,.cbz,.cbr"; required = true }
                    div {
                        label("row") { style = "color:inherit"; input(InputType.radio, name = "mode") { value = "parts"; checked = p.files.any { it.partIndex != null } }; +"Novos capítulos (acrescentar ao fim da sequência)" }
                        label("row") { style = "color:inherit"; input(InputType.radio, name = "mode") { value = "alternatives"; checked = p.files.none { it.partIndex != null } }; +"Outro formato da obra inteira" }
                    }
                    p { button(classes = "ghost") { +"Adicionar" } }
                }
            }
            form(action = "/admin/publications/${p.id}/delete", method = FormMethod.post) {
                onSubmit = "return confirm('Apagar a publicação, os arquivos e as posições de leitura dela?')"
                csrf(ctx)
                button(classes = "danger") { +"Apagar publicação" }
            }
        }
    }

    post("/publications/{id}") {
        val (_, f) = call.adminForm(s) ?: return@post
        val id = call.parameters["id"]!!
        val current = s.library.get(id) ?: return@post call.respond404()
        val identifiers = try {
            parseIdentifiers(f["identifiers"])
        } catch (e: IllegalArgumentException) {
            return@post call.redirectWith("/admin/publications/$id", err = e.message)
        }
        val seriesId = when (val sel = f["series_id"].orEmpty()) {
            "" -> null
            "__new__" -> f["series_new"]?.trim()?.takeIf { it.isNotEmpty() }?.let { s.library.createSeries(SeriesMeta(it, language = f["language"]?.trim()?.ifEmpty { null })).id }
                ?: return@post call.redirectWith("/admin/publications/$id", err = "Informe o nome da nova série.")
            else -> sel.takeIf { s.library.series(it) != null }
        }
        val meta = PubMeta(
            title = f["title"].orEmpty(),
            subtitle = f["subtitle"],
            authors = parseAuthors(f["authors"]),
            seriesId = seriesId,
            seriesPosition = f["series_position"]?.replace(',', '.')?.toDoubleOrNull(),
            language = f["language"],
            publisher = f["publisher"],
            published = f["published"],
            description = f["description"],
            subjects = f["subjects"].orEmpty().split(',').map { it.trim() }.filter { it.isNotEmpty() },
            identifiers = identifiers,
            readingDirection = f["readingDirection"] ?: current.readingDirection,
            layout = f["layout"] ?: current.layout,
        )
        s.library.updateMeta(id, meta)
        s.library.setCollections(id, f.all("collections").toSet())
        call.redirectWith("/admin/publications/$id", ok = "Metadados salvos.")
    }

    post("/publications/{id}/cover") {
        val (_, f) = call.adminForm(s) ?: return@post
        val id = call.parameters["id"]!!
        try {
            val file = f.files.firstOrNull() ?: throw IllegalArgumentException("Escolha uma imagem.")
            withContext(Dispatchers.IO) { s.library.setCustomCover(id, file.first.readBytes()) }
            call.redirectWith("/admin/publications/$id", ok = "Capa atualizada.")
        } catch (e: IllegalArgumentException) {
            call.redirectWith("/admin/publications/$id", err = e.message)
        } finally {
            f.cleanup()
        }
    }

    post("/publications/{id}/cover/reset") {
        call.adminForm(s) ?: return@post
        val id = call.parameters["id"]!!
        withContext(Dispatchers.IO) { s.library.removeCustomCover(id) }
        call.redirectWith("/admin/publications/$id", ok = "Capa gerada a partir do arquivo.")
    }

    post("/publications/{id}/files") {
        val (_, f) = call.adminForm(s) ?: return@post
        val id = call.parameters["id"]!!
        try {
            val pub = s.library.get(id) ?: return@post call.respond404()
            val parts = f["mode"] == "parts"
            withContext(Dispatchers.IO) {
                f.files.sortedWith(compareBy(NaturalOrder) { it.second }).forEach { (file, name) ->
                    val part = if (parts) {
                        val mt = MediaTypes.fromFileName(name)
                        val next = (s.library.get(id)!!.files.filter { it.mediaType == mt }.maxOfOrNull { it.partIndex ?: 0 } ?: 0) + 1
                        PartDto(next, guessNumber(name), null)
                    } else null
                    s.library.addFile(pub.id, file, name, part)
                }
            }
            call.redirectWith("/admin/publications/$id", ok = "Arquivos adicionados.")
        } catch (e: IllegalArgumentException) {
            call.redirectWith("/admin/publications/$id", err = e.message)
        } finally {
            f.cleanup()
        }
    }

    post("/publications/{id}/delete") {
        call.adminForm(s) ?: return@post
        withContext(Dispatchers.IO) { s.library.deletePublication(call.parameters["id"]!!) }
        call.redirectWith("/admin/publications", ok = "Publicação apagada.")
    }

    post("/files/{id}") {
        val (_, f) = call.adminForm(s) ?: return@post
        val file = s.library.file(call.parameters["id"]!!) ?: return@post call.respond404()
        try {
            val chapters = parseChapters(f["chapters_${file.id}"], file.mediaType == MediaTypes.EPUB)
            if (file.pages != null) chapters.firstOrNull { (it.page ?: 0) > file.pages }?.let {
                throw IllegalArgumentException("O capítulo na página ${it.page} passa do total de ${file.pages} páginas.")
            }
            s.library.updateFile(
                file.id, f["part_index"]?.toIntOrNull(), f["part_number"]?.replace(',', '.')?.toDoubleOrNull(), f["part_title"], chapters,
            )
            call.redirectWith("/admin/publications/${file.publicationId}", ok = "Arquivo salvo.")
        } catch (e: IllegalArgumentException) {
            call.redirectWith("/admin/publications/${file.publicationId}", err = e.message)
        }
    }

    post("/files/{id}/delete") {
        call.adminForm(s) ?: return@post
        val file = s.library.file(call.parameters["id"]!!) ?: return@post call.respond404()
        s.library.deleteFile(file.id)
        call.redirectWith("/admin/publications/${file.publicationId}", ok = "Arquivo removido.")
    }

    // ------------------------------------------------------------ import folder

    get("/import") {
        val ctx = call.adminOrRedirect(s) ?: return@get
        val dir = s.config.importDir
        val candidates = withContext(Dispatchers.IO) { s.library.importCandidates() }
        call.respondAdmin("Importar", ctx, "import") {
            h1 { +"Importar da pasta" }
            if (dir == null) {
                p { +"Nenhuma pasta de importação configurada. Defina "; code { +"PDSL_IMPORT_DIR" }; +" (no Docker Compose ela já aponta para "; code { +"./import" }; +")." }
                return@respondAdmin
            }
            p("muted") {
                +"Coloque arquivos em "; code { +dir.path }; +". Cada arquivo solto vira uma publicação. Cada pasta vira uma publicação com um arquivo por capítulo, na ordem natural dos nomes. Os arquivos são copiados; a pasta de importação não é alterada."
            }
            if (candidates.isEmpty()) p("muted") { +"A pasta está vazia." }
            if (candidates.isNotEmpty()) table {
                thead { tr { th { +"Item" }; th { +"Arquivos" }; th { +"" } } }
                tbody {
                    candidates.forEach { c ->
                        tr {
                            td { +(if (c.isDir) "📁 " else ""); +c.path }
                            td("small muted") { +(if (c.files.size == 1) c.files.first() else "${c.files.size} arquivos") }
                            td {
                                if (c.importedAs != null) {
                                    a("/admin/publications/${c.importedAs}") { +"Importado" }
                                } else {
                                    form(action = "/admin/import", method = FormMethod.post, classes = "row") {
                                        csrf(ctx)
                                        input(InputType.hidden, name = "name") { value = c.path }
                                        select {
                                            name = "readingDirection"
                                            option { value = ""; +"Direção: detectar" }
                                            DIRECTIONS.forEach { (v, l) -> option { value = v; +l } }
                                        }
                                        button(classes = "ghost") { +"Importar" }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    post("/import") {
        val (_, f) = call.adminForm(s) ?: return@post
        try {
            val id = withContext(Dispatchers.IO) { s.library.importEntry(f["name"].orEmpty(), f["readingDirection"]?.ifEmpty { null }) }
            call.redirectWith("/admin/import", ok = "Importado: ${s.library.get(id)?.title}")
        } catch (e: IllegalArgumentException) {
            call.redirectWith("/admin/import", err = e.message)
        }
    }

    // ------------------------------------------------------------ collections

    get("/collections") {
        val ctx = call.adminOrRedirect(s) ?: return@get
        val cols = s.library.collections()
        call.respondAdmin("Coleções", ctx, "cols") {
            h1 { +"Coleções" }
            p("muted") { +"Coleções aparecem como feeds na raiz do catálogo. Marque as publicações de cada coleção na página da publicação." }
            div("card") {
                form(action = "/admin/collections", method = FormMethod.post, classes = "row") {
                    csrf(ctx)
                    input(InputType.text, name = "title") { placeholder = "Nova coleção, ex.: Mangás"; required = true; style = "flex:1" }
                    button { +"Criar" }
                }
            }
            if (cols.isNotEmpty()) table {
                thead { tr { th { +"Nome" }; th { +"Feed" }; th { +"Publicações" }; th { } } }
                tbody {
                    cols.forEach { c ->
                        tr {
                            td {
                                form(action = "/admin/collections/${c.id}", method = FormMethod.post, classes = "row") {
                                    csrf(ctx)
                                    input(InputType.text, name = "title") { value = c.title; style = "flex:1" }
                                    button(classes = "ghost") { +"Renomear" }
                                }
                            }
                            td("small") { code { +"/catalog/collections/${c.slug}" } }
                            td { +c.count.toString() }
                            td {
                                form(action = "/admin/collections/${c.id}/delete", method = FormMethod.post) {
                                    csrf(ctx); button(classes = "danger") { +"Apagar" }
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    post("/collections") {
        val (_, f) = call.adminForm(s) ?: return@post
        try {
            s.library.createCollection(f["title"].orEmpty())
            call.redirectWith("/admin/collections", ok = "Coleção criada.")
        } catch (e: IllegalArgumentException) {
            call.redirectWith("/admin/collections", err = e.message)
        }
    }

    post("/collections/{id}") {
        val (_, f) = call.adminForm(s) ?: return@post
        f["title"]?.trim()?.takeIf { it.isNotEmpty() }?.let { s.library.renameCollection(call.parameters["id"]!!, it) }
        call.redirectWith("/admin/collections", ok = "Coleção renomeada.")
    }

    post("/collections/{id}/delete") {
        call.adminForm(s) ?: return@post
        s.library.deleteCollection(call.parameters["id"]!!)
        call.redirectWith("/admin/collections", ok = "Coleção apagada. As publicações continuam no acervo.")
    }

    // ------------------------------------------------------------ users and devices

    get("/users") {
        val ctx = call.adminOrRedirect(s) ?: return@get
        val users = s.accounts.listUsers()
        val sessions = s.accounts.allSessions().groupBy { it.userId }
        call.respondAdmin("Usuários", ctx, "users") {
            h1 { +"Usuários" }
            div("card") {
                h2 { style = "margin-top:0"; +"Criar conta" }
                form(action = "/admin/users", method = FormMethod.post) {
                    csrf(ctx)
                    div("grid") {
                        div { textField("Usuário", "username", null, required = true) }
                        div { textField("Senha (mínimo 8)", "password", null, InputType.password, required = true) }
                    }
                    label("row") { style = "color:inherit"; input(InputType.checkBox, name = "admin"); +"Administrador" }
                    p { button { +"Criar" } }
                }
            }
            users.forEach { u ->
                div("card") {
                    div("row") {
                        b { +u.username }
                        if (u.isAdmin) span("tag") { +"admin" }
                        span("muted small") { +"desde ${formatLocal(u.createdAt)} · ${s.progress.countForUser(u.id)} posições salvas" }
                    }
                    val devs = sessions[u.id].orEmpty()
                    if (devs.isEmpty()) p("muted small") { +"Nenhum dispositivo conectado." } else table {
                        thead { tr { th { +"Dispositivo" }; th { +"Cliente" }; th { +"Último acesso" }; th { } } }
                        tbody {
                            devs.forEach { d ->
                                tr {
                                    td { +d.name }
                                    td("small muted") { +(d.client ?: "—") }
                                    td("small") { +formatLocal(d.lastSeenAt) }
                                    td {
                                        form(action = "/admin/devices/${d.deviceId}/revoke", method = FormMethod.post) {
                                            csrf(ctx); button(classes = "ghost") { +"Desconectar" }
                                        }
                                    }
                                }
                            }
                        }
                    }
                    details {
                        summary { +"Gerenciar conta" }
                        form(action = "/admin/users/${u.id}/password", method = FormMethod.post, classes = "row") {
                            csrf(ctx)
                            input(InputType.password, name = "password") { placeholder = "Nova senha"; required = true; style = "max-width:260px" }
                            label("row") { style = "color:inherit;margin:0"; input(InputType.checkBox, name = "logout") { checked = true }; +"desconectar dispositivos" }
                            button(classes = "ghost") { +"Trocar senha" }
                        }
                        div("row") {
                            if (u.id != ctx.session.user.id) {
                                form(action = "/admin/users/${u.id}/admin", method = FormMethod.post, classes = "inline") {
                                    csrf(ctx)
                                    input(InputType.hidden, name = "admin") { value = if (u.isAdmin) "0" else "1" }
                                    button(classes = "ghost") { +(if (u.isAdmin) "Remover admin" else "Tornar admin") }
                                }
                                form(action = "/admin/users/${u.id}/delete", method = FormMethod.post, classes = "inline") {
                                    onSubmit = "return confirm('Apagar a conta ${u.username} e as posições de leitura dela?')"
                                    csrf(ctx)
                                    button(classes = "danger") { +"Apagar conta" }
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    post("/users") {
        val (_, f) = call.adminForm(s) ?: return@post
        try {
            withContext(Dispatchers.IO) { s.accounts.createUser(f["username"].orEmpty(), f["password"].orEmpty(), f.checked("admin")) }
            call.redirectWith("/admin/users", ok = "Conta criada.")
        } catch (e: Exception) {
            call.redirectWith("/admin/users", err = e.message)
        }
    }

    post("/users/{id}/password") {
        val (_, f) = call.adminForm(s) ?: return@post
        val id = call.parameters["id"]!!
        try {
            withContext(Dispatchers.IO) { s.accounts.setPassword(id, f["password"].orEmpty()) }
            if (f.checked("logout")) {
                s.accounts.sessions(id).forEach { s.accounts.revokeSession(it.deviceId) }
                s.events.closeUser(id)
            }
            call.redirectWith("/admin/users", ok = "Senha alterada.")
        } catch (e: IllegalArgumentException) {
            call.redirectWith("/admin/users", err = e.message)
        }
    }

    post("/users/{id}/admin") {
        val (ctx, f) = call.adminForm(s) ?: return@post
        val id = call.parameters["id"]!!
        if (id == ctx.session.user.id) return@post call.redirectWith("/admin/users", err = "Você não pode mudar o próprio acesso.")
        s.accounts.setAdmin(id, f["admin"] == "1")
        call.redirectWith("/admin/users", ok = "Permissão atualizada.")
    }

    post("/users/{id}/delete") {
        val (ctx, _) = call.adminForm(s) ?: return@post
        val id = call.parameters["id"]!!
        if (id == ctx.session.user.id) return@post call.redirectWith("/admin/users", err = "Você não pode apagar a própria conta.")
        s.events.closeUser(id)
        s.accounts.deleteUser(id)
        call.redirectWith("/admin/users", ok = "Conta apagada.")
    }

    post("/devices/{id}/revoke") {
        call.adminForm(s) ?: return@post
        val id = call.parameters["id"]!!
        s.accounts.revokeSession(id)
        s.events.closeDevice(id)
        call.redirectWith("/admin/users", ok = "Dispositivo desconectado.")
    }

    // ------------------------------------------------------------ invites

    get("/invites") {
        val ctx = call.adminOrRedirect(s) ?: return@get
        val invites = s.accounts.invites()
        val users = s.accounts.listUsers().associateBy { it.id }
        call.respondAdmin("Convites", ctx, "invites") {
            h1 { +"Convites" }
            p("muted") {
                +"Com o registro em modo convite, o app pede um código ao criar conta. Cada código vale para uma conta. Modo atual: "
                b { +registrationLabel(s.accounts.registration) }; +" ("; a("/admin/settings") { +"mudar" }; +")."
            }
            div("card") {
                form(action = "/admin/invites", method = FormMethod.post, classes = "row") {
                    csrf(ctx)
                    input(InputType.text, name = "note") { placeholder = "Para quem é (opcional)"; style = "flex:1" }
                    button { +"Gerar convite" }
                }
            }
            if (invites.isNotEmpty()) table {
                thead { tr { th { +"Código" }; th { +"Nota" }; th { +"Criado" }; th { +"Situação" }; th { } } }
                tbody {
                    invites.forEach { inv ->
                        tr {
                            td { code { +inv.code } }
                            td { +(inv.note ?: "") }
                            td("small") { +formatLocal(inv.createdAt) }
                            td("small") { +(inv.usedBy?.let { "usado por ${users[it]?.username ?: "conta apagada"} em ${formatLocal(inv.usedAt)}" } ?: if (inv.usedAt != null) "usado" else "disponível") }
                            td {
                                form(action = "/admin/invites/${inv.code}/delete", method = FormMethod.post) {
                                    csrf(ctx); button(classes = "ghost") { +"Apagar" }
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    post("/invites") {
        val (_, f) = call.adminForm(s) ?: return@post
        val inv = s.accounts.createInvite(f["note"])
        call.redirectWith("/admin/invites", ok = "Convite criado: ${inv.code}")
    }

    post("/invites/{code}/delete") {
        call.adminForm(s) ?: return@post
        s.accounts.deleteInvite(call.parameters["code"]!!)
        call.redirectWith("/admin/invites", ok = "Convite apagado.")
    }

    // ------------------------------------------------------------ settings

    get("/settings") {
        val ctx = call.adminOrRedirect(s) ?: return@get
        call.respondAdmin("Configurações", ctx, "settings") {
            h1 { +"Configurações" }
            form(action = "/admin/settings", method = FormMethod.post, classes = "card") {
                csrf(ctx)
                textField("Nome do servidor", "server_name", s.accounts.serverName, required = true)
                selectField(
                    "Registro de contas", "registration", s.accounts.registration,
                    Registration.ALL.map { it to registrationLabel(it) },
                )
                p("muted small") { +"Aberto: qualquer pessoa cria conta pelo app. Convite: precisa de um código. Fechado: só o administrador cria contas." }
                p { button { +"Salvar" } }
            }
            div("card") {
                h2 { style = "margin-top:0"; +"Ambiente" }
                table {
                    tbody {
                        tr { th { +"Endereço público" }; td { code { +call.baseUrl(s.config) }; if (s.config.publicUrl == null) span("muted small") { +" (detectado; defina PDSL_PUBLIC_URL para fixar)" } } }
                        tr { th { +"Pasta de dados" }; td { code { +s.config.dataDir.absolutePath } } }
                        tr { th { +"Pasta de importação" }; td { code { +(s.config.importDir?.absolutePath ?: "não configurada") } } }
                        tr { th { +"Protocolo" }; td { +"PDSL $PROTOCOL_VERSION" } }
                    }
                }
            }
        }
    }

    post("/settings") {
        val (_, f) = call.adminForm(s) ?: return@post
        f["server_name"]?.trim()?.takeIf { it.isNotEmpty() }?.let { s.accounts.setSetting("server_name", it) }
        f["registration"]?.takeIf { it in Registration.ALL }?.let { s.accounts.setSetting("registration", it) }
        call.redirectWith("/admin/settings", ok = "Configurações salvas.")
    }
}

private fun registrationLabel(mode: String) = when (mode) {
    Registration.OPEN -> "aberto"
    Registration.INVITE -> "por convite"
    else -> "fechado"
}

internal suspend fun ApplicationCall.respond404() =
    respondAdmin("Não encontrado", null, "", HttpStatusCode.NotFound) { p { +"Não encontrado. " ; a("/admin") { +"Voltar" } } }

