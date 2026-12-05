# PDSL Leitor (Android)

Cliente Android de referência do PDSL. Implementa a [especificação](../SPEC.md) do lado do cliente:
descoberta do servidor, login por dispositivo, catálogo, download e sincronização da posição de leitura.

## O que o app faz

| Área | Como funciona | SPEC |
|---|---|---|
| Conexão | Digita só o endereço; o app busca `/.well-known/pdsl`, mostra o nome da biblioteca e oferece "Entrar" ou "Criar conta" (com convite, se o servidor pedir). | 2, 3 |
| Dispositivos | Cada login vira um dispositivo com token próprio. A tela "Conta e dispositivos" lista os aparelhos e permite desconectar um perdido. Se o token for revogado, o app volta para o login. | 3.2, 3.3 |
| Catálogo | Início com "Continuar lendo" (`/catalog/reading`), coleções da raiz e "Adicionados recentemente"; aba Explorar navega pelos feeds; busca por título, autor ou série; paginação por cursor ao rolar. | 4.1–4.3 |
| Download | Retomável com `Range`, confere o `sha256` no fim. Livros baixados ficam na aba "Baixados" e abrem sem internet. | 4.6 |
| EPUB | Renderizado com o [Readium Kotlin Toolkit](https://github.com/readium/kotlin-toolkit): sumário, tamanho de letra, temas claro/sépia/escuro, rolagem contínua. | 5 |
| PDF | Renderizado com o `PdfRenderer` do Android; zoom com pinça e toque duplo. | 5 |
| CBZ / CBR | Páginas na ordem natural definida na SPEC 5.1. CBR via junrar (só RAR4). | 5.1 |
| Mangá (RTL) | `readingDirection: "rtl"` vira paginação da direita para a esquerda (toques, deslizar e a barra de páginas também invertem). | 4.4 |
| Webtoon (TTB) | `readingDirection: "ttb"` vira rolagem vertical contínua; o localizador guarda `pageProgression`. | 6.2 |
| Capítulos | Forma A (`files[].chapters`): lista de capítulos para pular. Forma B (`files[].part`): um arquivo por capítulo, com "Baixar todos" e, ao fim de cada capítulo, "Ler próximo". | 4.5 |
| Sincronização | Posição gravada localmente com `readAt` e enviada por `PUT` no máximo a cada 30 s, ao fechar o livro e ao ir para segundo plano. `409` aplica a posição do servidor. Offline, as posições ficam pendentes e são enviadas ao reconectar, seguido de `GET /progress?since=…`. | 6.4–6.6 |
| Tempo real | WebSocket em `{api}/events` com mensagem `auth`, reconexão exponencial (1 s → 60 s) e sincronização em lote após cada `ready`. Se o livro estiver aberto e chegar uma posição mais nova de outro aparelho, o app pergunta "Ir para lá?". Fechado em segundo plano para poupar bateria. | 6.8 |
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
│   ├── Downloads.kt        # download com Range + sha256
│   ├── LocalStore.kt       # estado local (posições, downloads) em JSON
│   └── SessionStore.kt     # token e dados do servidor
├── reader/
│   ├── OpenPlan.kt         # qual arquivo abrir e de onde (SPEC 6.7), contas de progression
│   ├── ComicOrder.kt       # ordem das páginas de CBZ/CBR (SPEC 5.1)
│   ├── ReaderRepository.kt # abre EPUB no Readium e converte localizadores
│   ├── epub/               # leitor EPUB (Readium + Compose por cima)
│   └── page/               # leitor de PDF/CBZ/CBR: paginado, mangá e webtoon
└── ui/                     # telas Compose (Material 3)
```

## Limitações conhecidas

- O localizador EPUB não envia `cfi` (o Readium não gera CFI); usa `href`, `chapterProgression` e `text`, que a SPEC aceita.
- Páginas duplas lado a lado ainda não estão implementadas.
- O token fica em SharedPreferences privadas, sem cifragem adicional.
- CBR em formato RAR5 não abre (limitação do junrar; o servidor de referência também recusa RAR5).
