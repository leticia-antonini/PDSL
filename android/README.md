# PDSL Leitor (Android)

Cliente Android de referência do PDSL. Implementa a [especificação](../SPEC.md) do lado do cliente:
descoberta do servidor, login por dispositivo, catálogo, download e sincronização da posição de leitura.
Desde a versão 0.2 do app, também marcadores, destaques e notas, séries, identificadores externos,
busca com filtros e avisos de capítulos e volumes novos. O app continua funcionando com servidores 0.1:
cada recurso novo só aparece quando o servidor o anuncia em `features`.

## O que o app faz

| Área | Como funciona | SPEC |
|---|---|---|
| Conexão | Digita só o endereço; o app busca `/.well-known/pdsl`, mostra o nome da biblioteca e oferece "Entrar" ou "Criar conta" (com convite, se o servidor pedir). | 2, 3 |
| Dispositivos | Cada login vira um dispositivo com token próprio. A tela "Conta e configurações" lista os aparelhos e permite desconectar um perdido. Se o token for revogado, o app volta para o login. | 3.2, 3.3 |
| Catálogo | Início com "Continuar lendo" (`/catalog/reading`), coleções da raiz e "Adicionados recentemente"; aba Explorar navega pelos feeds; paginação por cursor ao rolar, seguindo `page.next`, descartando repetidos pelo `id` e recomeçando do início num `invalid-cursor`. A descoberta é relida a cada vez que o app abre. | 2, 4.1, 4.2 |
| Busca | Texto livre mais os filtros que o servidor anuncia em `search.filters` (formato, idioma, autor, série, identificador `esquema:valor`) e ordenação de `search.sort`. Tocar no autor de um livro busca os outros livros dele. | 4.3 |
| Séries | Links para `/series/{id}/publications` abrem a tela da série, com capa, situação, volumes, sinopse e identificadores. No fim de um volume (EPUB, PDF ou quadrinho), o leitor oferece o próximo volume da série. | 4.9 |
| Identificadores | Na publicação e na série, os esquemas registrados viram chips: os que têm página (AniList, MyAnimeList, MangaDex, Goodreads…) abrem o navegador; ISBN e ISSN são copiados. Esquemas desconhecidos ficam de fora. | 4.10 |
| Anotações | EPUB: selecionar texto mostra "Destacar" e "Nota"; destaques são desenhados com as decorações do Readium e reencontrados pelo texto. PDF/CBZ/CBR: modo destaque desenha regiões (`rects`) arrastando o dedo, inclusive no mangá e no webtoon. Nos dois leitores: marcador da página, nota de ponto, lista com filtro e edição de cor e nota. Tudo gravado primeiro no aparelho, com `id` UUID v7 gerado no app, e enviado na hora; `409` troca a cópia local pela do servidor. | 7 |
| Notificações | Com o app aberto, o WebSocket assina o tópico `catalog`. Em segundo plano, o `WorkManager` consulta `/catalog/changes?since=…` (padrão 1 h, configurável a partir de 15 min). Avisa capítulos novos do que você já começou e volumes novos de séries que você lê (outras inclusões, desligadas por padrão); agrupa por publicação ou série e não repete a mesma mudança. Tocar abre a publicação. | 8.7 |
| Download | Retomável com `Range`, confere o `sha256` no fim. Livros baixados ficam na aba "Baixados" e abrem sem internet. | 4.6 |
| EPUB | Renderizado com o [Readium Kotlin Toolkit](https://github.com/readium/kotlin-toolkit): sumário, tamanho de letra, temas claro/sépia/escuro, rolagem contínua. | 5 |
| PDF | Renderizado com o `PdfRenderer` do Android; zoom com pinça e toque duplo. | 5 |
| CBZ / CBR | Páginas na ordem natural definida na SPEC 5.1. CBR via junrar (só RAR4). | 5.1 |
| Mangá (RTL) | `readingDirection: "rtl"` vira paginação da direita para a esquerda (toques, deslizar e a barra de páginas também invertem). | 4.4 |
| Webtoon (TTB) | `readingDirection: "ttb"` vira rolagem vertical contínua; o localizador guarda `pageProgression`. | 6.2 |
| Capítulos | Forma A (`files[].chapters`): lista de capítulos para pular. Forma B (`files[].part`): um arquivo por capítulo, com "Baixar todos" e, ao fim de cada capítulo, "Ler próximo". | 4.5 |
| Sincronização | Posição gravada localmente com `readAt` e enviada por `PUT` no máximo a cada 30 s, ao fechar o livro e ao ir para segundo plano. `409` aplica a posição do servidor. Offline, as posições ficam pendentes e são enviadas ao reconectar, seguido de `GET /progress?since=…`. O próximo `since` é o `until` devolvido pelo servidor, nunca o relógio do aparelho; `410 since-too-old` faz a sincronização completa. | 4.2.1, 6.4–6.6 |
| Tempo real | WebSocket em `{api}/events` com mensagem `auth` e `topics` (`progress`, `annotations`, `catalog`, conforme as capacidades do servidor), reconexão exponencial (1 s → 60 s) e sincronização em lote após cada `ready`. Se o livro estiver aberto e chegar uma posição mais nova de outro aparelho, o app pergunta "Ir para lá?"; destaques de outro aparelho aparecem na hora, sem mover a página. Fechado em segundo plano para poupar bateria. | 8 |
| Troca de arquivo | Mesmo arquivo usa o localizador exato; arquivo substituído ou outro formato (ex.: EPUB → PDF) usa `progression`, como na tabela da SPEC 6.7. | 6.7 |

## Requisitos

- Android 12 (API 31) ou mais novo. A versão mínima alta permite Material You (cores do papel de parede),
  `ImageDecoder` com AVIF e APIs de janela mais recentes.
- Para compilar: Android Studio recente (AGP 9.5, Gradle 9.6, Kotlin 2.5) com o SDK 37.1 instalado.

## Compilar e instalar

```bash
cd android
./gradlew :app:assembleDebug        # gera app/build/outputs/apk/debug/app-debug.apk
./gradlew :app:installDebug         # instala no aparelho conectado
./gradlew :app:testDebugUnitTest    # testes da lógica de sincronização, ordem de páginas e URLs
```

Ou abra a pasta `android/` no Android Studio e use **Run**.

## APK de release automático

O workflow [`.github/workflows/android-release.yml`](../.github/workflows/android-release.yml) roda a cada release
publicada no GitHub: compila, roda os testes, assina com `app/release.keystore` e anexa
`pdsl-leitor-<versão>.apk` (e o `.sha256`) à release. A versão vem da tag: `v0.3.1` vira
`versionName` 0.3.1 e `versionCode` 301. Para gerar o APK de uma tag antiga, use "Run workflow" na aba Actions.

> **Atenção:** a chave de assinatura e as senhas estão no repositório, que é público. Qualquer pessoa pode
> assinar um APK que o Android aceita como atualização deste app. Foi uma escolha consciente para a
> demonstração; para distribuir o app de verdade, gere outra chave e guarde-a nos Secrets do GitHub.
> APKs de release antigos (assinados com a chave de debug) precisam ser desinstalados antes de instalar o novo.

## Testar com o servidor de referência

1. Suba o servidor com o `docker compose` da pasta `server/` (porta 8080).
2. Cadastre livros pela interface de administração do servidor.
3. No app, use o endereço da máquina na rede local, por exemplo `http://192.168.0.10:8080`.
   No emulador, o computador é `http://10.0.2.2:8080`.
4. Para ver a sincronização ao vivo, entre com a mesma conta em dois aparelhos (ou num aparelho e no emulador),
   abra o mesmo livro nos dois e vire páginas em um deles.

O app aceita HTTP sem TLS para facilitar o uso em rede local. Fora de casa, use HTTPS (SPEC 1.4).

## Estrutura

```
app/src/main/java/dev/pdsl/reader/
├── PdslApp.kt              # injeção de dependências manual, OkHttp/Ktor, ciclo de vida do app
├── MainActivity.kt         # navegação (Navigation 3)
├── data/
│   ├── Models.kt           # objetos JSON do protocolo
│   ├── PdslApi.kt          # endpoints HTTP
│   ├── EventsClient.kt     # WebSocket /events
│   ├── SyncManager.kt      # regra "o mais recente vence", envio agrupado, offline
│   ├── AnnotationManager.kt # marcadores, destaques e notas com sincronização offline
│   ├── Catalog.kt          # busca com filtros, identificadores externos, ordem da série
│   ├── CatalogNotifier.kt  # regras de notificação de capítulos e volumes novos
│   ├── Downloads.kt        # download com Range + sha256
│   ├── LocalStore.kt       # estado local (posições, downloads) em JSON
│   └── SessionStore.kt     # token e dados do servidor
├── reader/
│   ├── OpenPlan.kt         # qual arquivo abrir e de onde (SPEC 6.7), contas de progression
│   ├── ComicOrder.kt       # ordem das páginas de CBZ/CBR (SPEC 5.1)
│   ├── ReaderRepository.kt # abre EPUB no Readium, converte localizadores, próximo volume
│   ├── AnnotationSheets.kt # editor e lista de anotações dos dois leitores
│   ├── epub/               # leitor EPUB (Readium + Compose por cima)
│   └── page/               # leitor de PDF/CBZ/CBR: paginado, mangá, webtoon e regiões destacadas
├── notify/                 # canal de notificações e tarefa periódica (WorkManager)
└── ui/                     # telas Compose (Material 3)
```

## Limitações conhecidas

- O localizador EPUB não envia `cfi` (o Readium não gera CFI); usa `href`, `chapterProgression` e `text`, que a SPEC aceita.
- Páginas duplas lado a lado ainda não estão implementadas.
- Destaques em PDF são regiões desenhadas à mão; o app ainda não usa a camada de texto do PDF para selecionar palavras.
- Um destaque de EPUB guarda o `end` com a mesma posição do início (o Readium não informa onde a seleção termina); o trecho é reencontrado por `text.highlight`.
- O token fica em SharedPreferences privadas, sem cifragem adicional.
- CBR em formato RAR5 não abre (limitação do junrar; o servidor de referência também recusa RAR5).
