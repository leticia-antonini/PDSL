package dev.pdsl.server

import io.ktor.server.response.respondFile
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.html.*

private val STATUS_LABELS = listOf(
    "" to "Desconhecida",
    "ongoing" to "Em andamento",
    "completed" to "Concluída",
    "hiatus" to "Em pausa",
    "cancelled" to "Cancelada",
)

/** Admin pages for series (spec 4.9). Mounted inside the /admin route. */
fun Route.adminSeries(s: Services) {

    get("/series") {
        val ctx = call.adminOrRedirect(s) ?: return@get
        val all = s.library.allSeries()
        call.respondAdmin("Séries", ctx, "series") {
            h1 { +"Séries" }
            p("muted") { +"Uma série agrupa volumes em ordem. Os apps mostram a série e oferecem o próximo volume ao terminar um livro." }
            div("card") {
                form(action = "/admin/series", method = FormMethod.post, classes = "row") {
                    csrf(ctx)
                    input(InputType.text, name = "name") { placeholder = "Nova série, ex.: Berserk"; required = true; style = "flex:1" }
                    button { +"Criar" }
                }
            }
            if (all.isEmpty()) p("muted") { +"Nenhuma série ainda. Séries também são criadas ao enviar arquivos com metadados de série." }
            div("pubs") {
                all.forEach { ser ->
                    a("/admin/series/${ser.id}", classes = "pub") {
                        if (ser.hasCover) img(src = "/admin/series/${ser.id}/cover?thumb=1&v=${ser.updatedAt}", alt = "") { attributes["loading"] = "lazy" }
                        else div("nocover") { +"sem capa" }
                        div("t") { +ser.name }
                        div("a") {
                            +"${ser.publicationCount} ${if (ser.publicationCount == 1) "volume" else "volumes"}"
                            ser.totalVolumes?.let { +" de $it" }
                        }
                        div {
                            STATUS_LABELS.firstOrNull { it.first == ser.status && it.first.isNotEmpty() }?.let { span("tag") { +it.second } }
                            ser.language?.let { span("tag") { +it } }
                        }
                    }
                }
            }
        }
    }

    post("/series") {
        val (_, f) = call.adminForm(s) ?: return@post
        try {
            val ser = s.library.createSeries(SeriesMeta(f["name"].orEmpty()))
            call.redirectWith("/admin/series/${ser.id}", ok = "Série criada. Agora associe os volumes na página de cada publicação.")
        } catch (e: IllegalArgumentException) {
            call.redirectWith("/admin/series", err = e.message)
        }
    }

    get("/series/{id}/cover") {
        call.adminOrRedirect(s) ?: return@get
        val f = s.library.seriesCover(call.parameters["id"]!!, call.request.queryParameters["thumb"] != null) ?: return@get call.respond404()
        call.respondFile(f)
    }

    get("/series/{id}") {
        val ctx = call.adminOrRedirect(s) ?: return@get
        val ser = s.library.series(call.parameters["id"]!!) ?: return@get call.respond404()
        val vols = s.library.volumes(ser.id)
        call.respondAdmin(ser.name, ctx, "series") {
            div("row") { a("/admin/series", classes = "muted") { +"← Séries" } }
            h1 { +ser.name }
            div("row") {
                style = "align-items:flex-start;gap:24px"
                div {
                    style = "width:180px"
                    if (ser.hasCover) img(src = "/admin/series/${ser.id}/cover?v=${ser.updatedAt}", alt = "Capa") { style = "width:180px;border-radius:6px;border:1px solid var(--line)" }
                    else div("muted") { +"Sem capa" }
                    p("muted small") { +(if (ser.customCover) "Capa própria da série." else "Usa a capa do primeiro volume.") }
                    form(action = "/admin/series/${ser.id}/cover", method = FormMethod.post, encType = FormEncType.multipartFormData) {
                        csrf(ctx)
                        label { +"Capa própria" }
                        input(InputType.file, name = "cover") { accept = "image/*"; required = true }
                        p { button(classes = "ghost") { +"Enviar capa" } }
                    }
                    if (ser.customCover) form(action = "/admin/series/${ser.id}/cover/reset", method = FormMethod.post) {
                        csrf(ctx); button(classes = "ghost") { +"Usar capa do 1º volume" }
                    }
                }
                div {
                    style = "flex:1;min-width:300px"
                    form(action = "/admin/series/${ser.id}", method = FormMethod.post, classes = "card") {
                        csrf(ctx)
                        textField("Nome", "name", ser.name, required = true)
                        textField("Autores (separados por ;, papel entre parênteses)", "authors", formatAuthors(ser.authors))
                        div("grid") {
                            div { textField("Idioma (BCP 47)", "language", ser.language, placeholder = "ex.: pt-BR") }
                            div { selectField("Situação", "status", ser.status ?: "", STATUS_LABELS) }
                            div { textField("Total de volumes da obra", "total_volumes", ser.totalVolumes?.toString(), InputType.number) }
                        }
                        textArea("Sinopse", "description", ser.description)
                        textArea(
                            "Identificadores da obra (um por linha, esquema:valor)", "identifiers", formatIdentifiers(ser.identifiers),
                            hint = "Ex.: anilist:30002, myanimelist:2, mangadex:<uuid>, mangaupdates:…, kitsu:…, comicvine:4050-N, issn:0028-0836.", rows = 3,
                        )
                        p { button { +"Salvar série" } }
                    }
                }
            }

            h2 { +"Volumes (${vols.size})" }
            p("muted small") { +"Ordem: posição crescente; volumes sem posição vão para o fim. Para incluir um volume, escolha esta série na página da publicação." }
            if (vols.isNotEmpty()) form(action = "/admin/series/${ser.id}/positions", method = FormMethod.post, classes = "card") {
                csrf(ctx)
                table {
                    thead { tr { th { +"Posição" }; th { +"Publicação" }; th { +"Formatos" } } }
                    tbody {
                        vols.forEach { v ->
                            tr {
                                td {
                                    style = "width:120px"
                                    input(InputType.text, name = "pos_${v.id}") { value = formatNumber(v.seriesPosition); placeholder = "—" }
                                }
                                td { a("/admin/publications/${v.id}") { +v.title }; v.subtitle?.let { span("muted") { +" — $it" } } }
                                td { v.files.map { it.mediaType }.distinct().forEach { span("tag") { +MediaTypes.label(it) } } }
                            }
                        }
                    }
                }
                p { button(classes = "ghost") { +"Salvar posições" } }
            }
            form(action = "/admin/series/${ser.id}/delete", method = FormMethod.post) {
                onSubmit = "return confirm('Apagar a série? Os volumes continuam no acervo, sem série.')"
                csrf(ctx)
                button(classes = "danger") { +"Apagar série" }
            }
        }
    }

    post("/series/{id}") {
        val (_, f) = call.adminForm(s) ?: return@post
        val id = call.parameters["id"]!!
        s.library.series(id) ?: return@post call.respond404()
        try {
            s.library.updateSeries(
                id,
                SeriesMeta(
                    name = f["name"].orEmpty(),
                    description = f["description"],
                    authors = parseAuthors(f["authors"]),
                    language = f["language"],
                    status = f["status"]?.ifEmpty { null },
                    totalVolumes = f["total_volumes"]?.trim()?.toIntOrNull(),
                    identifiers = parseIdentifiers(f["identifiers"]),
                ),
            )
            call.redirectWith("/admin/series/$id", ok = "Série salva.")
        } catch (e: IllegalArgumentException) {
            call.redirectWith("/admin/series/$id", err = e.message)
        }
    }

    post("/series/{id}/positions") {
        val (_, f) = call.adminForm(s) ?: return@post
        val id = call.parameters["id"]!!
        s.library.volumes(id).forEach { v ->
            val text = f["pos_${v.id}"]?.trim()?.replace(',', '.') ?: return@forEach
            val pos = if (text.isEmpty()) null else text.toDoubleOrNull() ?: return@post call.redirectWith("/admin/series/$id", err = "Posição inválida: $text")
            s.library.setSeries(v.id, id, pos)
        }
        call.redirectWith("/admin/series/$id", ok = "Posições salvas.")
    }

    post("/series/{id}/cover") {
        val (_, f) = call.adminForm(s) ?: return@post
        val id = call.parameters["id"]!!
        try {
            val file = f.files.firstOrNull() ?: throw IllegalArgumentException("Escolha uma imagem.")
            withContext(Dispatchers.IO) { s.library.setSeriesCover(id, file.first.readBytes()) }
            call.redirectWith("/admin/series/$id", ok = "Capa atualizada.")
        } catch (e: IllegalArgumentException) {
            call.redirectWith("/admin/series/$id", err = e.message)
        } finally {
            f.cleanup()
        }
    }

    post("/series/{id}/cover/reset") {
        call.adminForm(s) ?: return@post
        val id = call.parameters["id"]!!
        s.library.removeSeriesCover(id)
        call.redirectWith("/admin/series/$id", ok = "A série volta a usar a capa do primeiro volume.")
    }

    post("/series/{id}/delete") {
        call.adminForm(s) ?: return@post
        s.library.deleteSeries(call.parameters["id"]!!)
        call.redirectWith("/admin/series", ok = "Série apagada. Os volumes continuam no acervo.")
    }
}
