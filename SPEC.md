# PDSL — Protocolo de Distribuição e Sincronização de Leitura

**Versão:** 0.1 (rascunho)
**Status:** Rascunho para discussão. Nada aqui é estável.
**Data:** 2026-12-05

---

## 1. Introdução

### 1.1 Motivação

O OPDS é o padrão mais usado para distribuir catálogos de livros digitais, mas tem duas limitações que motivam o PDSL:

1. **Não há sincronização nativa de leitura.** Cada cliente e servidor inventa a sua própria forma de guardar "onde parei" (ou não guarda), e a posição não acompanha o leitor entre dispositivos.
2. **O suporte a formatos além do EPUB é fraco.** Quadrinhos (CBZ/CBR), PDFs e mangás são tratados como anexos genéricos, sem uma forma padronizada de dizer "estou na página 42" ou "este título é lido da direita para a esquerda".

O PDSL é um protocolo **novo**, não uma extensão do OPDS. Ele define, numa única especificação, como um servidor self-hosted expõe um catálogo e como os clientes sincronizam a posição de leitura de cada usuário.

### 1.2 Escopo desta versão

Dentro do escopo:

- Descoberta do servidor e das suas capacidades.
- Contas de usuário por servidor e autenticação.
- Catálogo: navegação, busca, metadados e download das publicações.
- Formatos: EPUB, PDF, CBZ e CBR.
- Sincronização da **posição de leitura**, com localizadores adequados a cada formato.

Fora do escopo (por enquanto):

- Marcadores, destaques, anotações, status de leitura (lido/lendo) e coleções do usuário.
- Sincronização peer-to-peer entre dispositivos.
- DRM, venda ou empréstimo de publicações.
- Federação entre servidores.
- Ponte de compatibilidade com OPDS (expor o catálogo também como feed OPDS).

### 1.3 Terminologia

As palavras **DEVE**, **NÃO DEVE**, **DEVERIA**, **NÃO DEVERIA** e **PODE** seguem o sentido de MUST, MUST NOT, SHOULD, SHOULD NOT e MAY da [RFC 2119](https://www.rfc-editor.org/rfc/rfc2119).

| Termo | Significado |
|---|---|
| **Servidor** | Instância self-hosted que guarda as publicações, as contas e as posições de leitura. |
| **Cliente** | Aplicativo de leitura (celular, e-reader, navegador, desktop). |
| **Dispositivo** | Uma instalação específica de um cliente, identificada pelo servidor. |
| **Publicação** | Uma obra do catálogo (um livro, um volume de mangá, uma edição de quadrinho). |
| **Arquivo** | Um arquivo baixável da publicação (ex.: o EPUB de um livro, ou o PDF de um capítulo de mangá). Uma publicação pode ter vários arquivos: formatos alternativos e/ou partes em sequência (seção 4.5). |
| **Parte** | Um arquivo que contém só um trecho da publicação (ex.: um capítulo), lido em sequência com as outras partes. |
| **Localizador** | Objeto JSON que descreve um ponto exato dentro de um arquivo. |
| **Progresso** | A posição de leitura atual de um usuário numa publicação. |

### 1.4 Convenções gerais

- Transporte: HTTP/1.1 ou superior. O servidor **DEVE** aceitar HTTPS e **NÃO DEVERIA** aceitar autenticação por HTTP sem TLS fora de redes locais.
- Corpo das mensagens: JSON (`application/json`, UTF-8).
- Datas: [RFC 3339](https://www.rfc-editor.org/rfc/rfc3339) em UTC com milissegundos, ex.: `2026-12-05T11:47:12.345Z`.
- Identificadores: strings opacas geradas pelo servidor. O cliente **NÃO DEVE** interpretar o seu conteúdo.
- Campos desconhecidos **DEVEM** ser ignorados pelo cliente e pelo servidor, para permitir evolução do protocolo.
- Erros seguem *Problem Details* ([RFC 9457](https://www.rfc-editor.org/rfc/rfc9457)), com `Content-Type: application/problem+json` (ver seção 8).

---

## 2. Descoberta

O cliente recebe do usuário apenas o endereço do servidor (ex.: `https://livros.minhacasa.net`). A partir dele, busca o documento de descoberta:

```
GET /.well-known/pdsl
```

Resposta:

```json
{
  "pdsl": "0.1",
  "name": "Biblioteca da Letícia",
  "api": "https://livros.minhacasa.net/api/v0",
  "auth": {
    "methods": ["password"],
    "registration": "invite"
  },
  "formats": [
    "application/epub+zip",
    "application/pdf",
    "application/vnd.comicbook+zip",
    "application/vnd.comicbook-rar"
  ],
  "features": ["search", "progress", "events"]
}
```

| Campo | Obrigatório | Descrição |
|---|---|---|
| `pdsl` | sim | Versão do protocolo implementada. |
| `name` | não | Nome legível da instância. |
| `api` | sim | URL base de todos os endpoints a seguir. |
| `auth.methods` | sim | Métodos de login aceitos. Nesta versão, apenas `password`. |
| `auth.registration` | sim | `open` (qualquer um cria conta), `invite` (precisa de convite) ou `closed` (só o administrador cria contas). |
| `formats` | sim | Tipos de mídia que o servidor pode entregar. |
| `features` | sim | Capacidades opcionais. Nesta versão: `search`, `progress` e `events` (seção 6.8). |

Todos os caminhos das seções seguintes são relativos a `api`.

---

## 3. Contas e autenticação

Cada servidor tem as suas próprias contas. Não há identidade compartilhada entre servidores.

### 3.1 Criar conta

```
POST /accounts
```

```json
{
  "username": "leticia",
  "password": "••••••••",
  "invite": "código-opcional"
}
```

- Permitido apenas se `auth.registration` for `open` ou `invite` (neste caso, `invite` é obrigatório).
- Resposta `201 Created` com o objeto da conta (sem a senha).

### 3.2 Login e registro do dispositivo

O login cria uma **sessão de dispositivo**. Cada dispositivo tem o seu próprio token, para que o usuário possa revogar um aparelho perdido sem afetar os outros.

```
POST /sessions
```

```json
{
  "username": "leticia",
  "password": "••••••••",
  "device": {
    "name": "Kobo da sala",
    "client": "LeitorX/2.3"
  }
}
```

Resposta `201 Created`:

```json
{
  "token": "pdsl_8f3a…",
  "deviceId": "dev_01H…",
  "expiresAt": null
}
```

O cliente envia o token em todas as requisições seguintes:

```
Authorization: Bearer pdsl_8f3a…
```

- `expiresAt: null` significa que o token vale até ser revogado. O servidor **PODE** definir expiração.
- Token inválido ou revogado gera `401 Unauthorized`.

### 3.3 Gerenciar dispositivos

| Método | Caminho | Ação |
|---|---|---|
| `GET` | `/sessions` | Lista os dispositivos conectados à conta. |
| `DELETE` | `/sessions/{deviceId}` | Revoga um dispositivo (logout remoto). |
| `DELETE` | `/sessions/current` | Logout do dispositivo atual. |

### 3.4 Recuperação de senha

O PDSL não define um fluxo de recuperação ou troca de senha. Cada implementação de servidor decide como fazer isso (por exemplo, pelo administrador ou por e-mail).

> **Suposição:** login só por usuário e senha nesta versão. OAuth/OIDC fica para depois, já que o foco é self-hosted simples (ver Questões em aberto).

---

## 4. Catálogo

### 4.1 Feeds

O catálogo é organizado em **feeds**. Um feed é uma lista paginada que pode conter **navegação** (links para outros feeds) e/ou **publicações**.

```
GET /catalog
```

```json
{
  "id": "root",
  "title": "Biblioteca",
  "navigation": [
    { "title": "Adicionados recentemente", "href": "/catalog/recent" },
    { "title": "Mangás", "href": "/catalog/collections/mangas" },
    { "title": "Por autor", "href": "/catalog/authors" }
  ],
  "publications": [],
  "page": { "size": 50, "next": null }
}
```

Feeds que o servidor **DEVE** oferecer:

| Caminho | Conteúdo |
|---|---|
| `/catalog` | Feed raiz. |
| `/catalog/recent` | Publicações ordenadas pela data de inclusão no servidor, da mais nova para a mais antiga. |
| `/catalog/reading` | Publicações com progresso do usuário, ordenadas pela última leitura. Base para "Continuar lendo". |

Os demais feeds (por autor, série, coleção, gênero) são livres e descobertos pela navegação.

### 4.2 Paginação

A paginação usa cursor opaco:

```
GET /catalog/recent?cursor=eyJvZmZzZXQiOjUwfQ&size=50
```

- `page.next` contém a URL da próxima página, ou `null` no fim.
- `size` é uma sugestão; o servidor **PODE** limitar o máximo.

### 4.3 Busca

Disponível quando `features` contém `search`.

```
GET /catalog/search?q=berserk&format=application/pdf
```

| Parâmetro | Descrição |
|---|---|
| `q` | Texto livre (título, autor, série). |
| `author`, `series`, `language` | Filtros opcionais. |
| `format` | Restringe a publicações com arquivo nesse formato. |

A resposta é um feed (seção 4.1).

### 4.4 Publicação

```
GET /publications/{publicationId}
```

```json
{
  "id": "pub_7Kq…",
  "title": "Berserk",
  "subtitle": "Volume 1",
  "authors": [{ "name": "Kentaro Miura", "role": "author" }],
  "series": { "name": "Berserk", "position": 1 },
  "language": "pt-BR",
  "publisher": "Panini",
  "published": "2005-03-01",
  "description": "…",
  "subjects": ["Mangá", "Fantasia sombria"],
  "identifiers": [{ "scheme": "isbn", "value": "9788573517893" }],
  "addedAt": "2026-11-30T18:02:00.000Z",
  "updatedAt": "2026-11-30T18:02:00.000Z",
  "readingDirection": "rtl",
  "layout": "fixed",
  "cover": {
    "href": "/publications/pub_7Kq…/cover",
    "thumbnail": "/publications/pub_7Kq…/cover?size=thumb"
  },
  "files": [
    {
      "id": "file_A1…",
      "mediaType": "application/pdf",
      "size": 187234567,
      "pages": 232,
      "sha256": "9b1c…",
      "href": "/files/file_A1…"
    }
  ]
}
```

Campos importantes para o leitor:

| Campo | Valores | Descrição |
|---|---|---|
| `readingDirection` | `ltr`, `rtl`, `ttb` | Direção de leitura. `rtl` é o padrão para mangá; `ttb` para webtoons (rolagem vertical). Padrão: `ltr`. |
| `layout` | `reflowable`, `fixed` | `reflowable` para EPUB comum; `fixed` para PDF, quadrinhos e EPUB de layout fixo. |
| `files[].pages` | inteiro | Número de páginas. **DEVE** existir para PDF, CBZ e CBR. |
| `files[].part` | objeto | Presente só quando o arquivo é uma parte de uma sequência (seção 4.5). |
| `files[].chapters` | lista | Capítulos dentro do arquivo, quando houver (seção 4.5). |
| `files[].sha256` | hex | Hash do arquivo. Permite ao cliente saber se o arquivo mudou (seção 6.7). |

Nas listas dos feeds, cada item de `publications` usa o mesmo formato, e o servidor **PODE** omitir `description`, `subjects` e `identifiers` para reduzir o tamanho.

### 4.5 Mangá, capítulos e publicações em partes

Mangás são distribuídos como PDF (ou CBZ/CBR, se o servidor tiver). O protocolo não define um formato próprio para mangá: o que o diferencia é o metadado `readingDirection: "rtl"`.

> **Suposição:** o administrador do servidor define `readingDirection` por publicação ou por coleção. O protocolo não tenta detectar isso automaticamente.

Um mangá (ou qualquer publicação) pode chegar ao servidor de duas formas, e o servidor **DEVE** suportar as duas:

**Forma A: um único arquivo com vários capítulos.** O arquivo traz a lista de capítulos em `chapters`, indicando a página em que cada um começa:

```json
"files": [
  {
    "id": "file_A1…",
    "mediaType": "application/pdf",
    "pages": 232,
    "href": "/files/file_A1…",
    "chapters": [
      { "number": 1, "title": "O Espadachim Negro", "page": 1 },
      { "number": 2, "title": "A Marca", "page": 49 },
      { "number": 3, "title": "O Guardião do Mal", "page": 97 }
    ]
  }
]
```

| Campo | Obrigatório | Descrição |
|---|---|---|
| `chapters[].page` | sim (PDF, CBZ, CBR) | Página onde o capítulo começa, com a mesma contagem do localizador `page`. |
| `chapters[].href` | sim (EPUB) | Documento do EPUB onde o capítulo começa. |
| `chapters[].number` | não | Número do capítulo (pode ser decimal, ex.: `10.5`). |
| `chapters[].title` | não | Título do capítulo. |

O servidor **DEVERIA** preencher `chapters` a partir do sumário do arquivo (índice do PDF, navegação do EPUB) ou do que o administrador cadastrar. A lista é opcional: sem ela, o arquivo é lido como uma sequência simples de páginas.

**Forma B: um arquivo por capítulo.** Cada capítulo é um arquivo separado, marcado com `part`. Os arquivos com `part` formam uma única sequência de leitura, na ordem de `part.index`:

```json
"files": [
  {
    "id": "file_C1…",
    "mediaType": "application/pdf",
    "pages": 48,
    "href": "/files/file_C1…",
    "part": { "index": 1, "number": 1, "title": "O Espadachim Negro" }
  },
  {
    "id": "file_C2…",
    "mediaType": "application/pdf",
    "pages": 48,
    "href": "/files/file_C2…",
    "part": { "index": 2, "number": 2, "title": "A Marca" }
  }
]
```

| Campo | Obrigatório | Descrição |
|---|---|---|
| `part.index` | sim | Posição na sequência, inteiro a partir de 1, sem repetição dentro do mesmo formato. Define a ordem de leitura. |
| `part.number` | não | Número do capítulo como exibido ao leitor (pode ser decimal, ex.: `10.5`). |
| `part.title` | não | Título do capítulo. |

Regras:

- Arquivos com `part` e o mesmo `mediaType` formam uma sequência. Arquivos sem `part` são formatos alternativos da publicação inteira, como antes.
- Uma publicação **NÃO DEVE** misturar, no mesmo `mediaType`, arquivos com e sem `part`.
- Um arquivo-parte **PODE** ter `chapters`, se ele próprio tiver mais de um capítulo (ex.: um volume dividido em arquivos de dois capítulos).
- Quando um capítulo novo é adicionado (mangá em andamento), o servidor acrescenta um arquivo com o próximo `part.index` e atualiza `updatedAt` da publicação. Posições já salvas continuam válidas, porque apontam para o arquivo e a página (seção 6.2).
- Ao terminar uma parte, o cliente **DEVERIA** oferecer a próxima parte da sequência.

Como a publicação é organizada (um volume inteiro por publicação, ou uma série inteira com todos os capítulos) é escolha do administrador. Volumes diferentes de uma mesma série continuam ligados pelo campo `series`.

### 4.6 Download

```
GET /files/{fileId}
```

- O servidor **DEVE** suportar requisições `Range` (RFC 9110), para downloads retomáveis e para clientes que leem PDFs grandes sob demanda.
- O servidor **DEVERIA** enviar `ETag` com o valor de `sha256`.
- Resposta com o `Content-Type` do formato (seção 5).

### 4.7 Capa

```
GET /publications/{publicationId}/cover?size=thumb|full
```

Retorna uma imagem (JPEG, PNG ou WebP). Para PDF e quadrinhos sem capa definida, o servidor **DEVERIA** gerar a capa a partir da primeira página.

### 4.8 Gestão do acervo

O PDSL é somente leitura para o catálogo: os clientes não enviam, editam nem removem publicações. Incluir arquivos, corrigir metadados (como `readingDirection`) e organizar coleções é responsabilidade da interface de administração de cada implementação de servidor, que está fora deste protocolo.

---

## 5. Formatos

| Formato | Tipo de mídia | Layout | Localizador (seção 6.2) |
|---|---|---|---|
| EPUB 2/3 | `application/epub+zip` | `reflowable` ou `fixed` | `epub` |
| PDF | `application/pdf` | `fixed` | `page` |
| CBZ | `application/vnd.comicbook+zip` | `fixed` | `page` |
| CBR | `application/vnd.comicbook-rar` | `fixed` | `page` |

### 5.1 Ordem das páginas em CBZ e CBR

Arquivos de quadrinhos são apenas pacotes de imagens, e a ordem das páginas não está escrita em lugar nenhum. Para que dois clientes concordem sobre o que é "a página 12", o PDSL fixa a regra:

1. Considerar apenas arquivos de imagem (`.jpg`, `.jpeg`, `.png`, `.webp`, `.gif`, `.avif`), em qualquer pasta do pacote.
2. Ignorar arquivos e pastas ocultos (nome começando com `.`) e a pasta `__MACOSX`.
3. Ordenar pelo caminho completo em **ordem natural** (`2.jpg` antes de `10.jpg`), sem diferenciar maiúsculas de minúsculas.
4. A primeira imagem nessa ordem é a página 1.

O servidor **DEVE** informar em `files[].pages` o total calculado com essa regra.

> **Suposição:** se existir um `ComicInfo.xml` com ordem de páginas própria, ela é ignorada nesta versão, para manter a regra simples e determinística.

### 5.2 Novos formatos

Um servidor **PODE** oferecer outros formatos (ex.: CB7, DjVu). Se o formato for paginado, ele usa o localizador `page`; caso contrário, o cliente que não conhecer o formato apenas o baixa, sem sincronizar posição.

---

## 6. Sincronização da posição de leitura

Disponível quando `features` contém `progress`.

### 6.1 Modelo

- Existe **um progresso por usuário e por publicação**. O servidor guarda apenas a última posição; não há histórico de posições anteriores.
- O progresso aponta para um **arquivo** específico da publicação, porque um localizador de EPUB não faz sentido num PDF. Numa publicação em partes, o arquivo é a parte (capítulo) que está sendo lida.
- A regra de conflito é **o mais recente vence**: vale a posição com o `readAt` mais novo (seção 6.4).

### 6.2 Localizadores

Todo localizador tem uma parte comum e uma parte específica do formato.

**Parte comum** (obrigatória em todos):

| Campo | Tipo | Descrição |
|---|---|---|
| `type` | string | `epub` ou `page`. |
| `progression` | número de 0 a 1 | Fração lida da publicação inteira. Serve para mostrar "37%" e como plano B quando o localizador exato não pode ser usado. Numa publicação em partes (seção 4.5, forma B), conta todas as partes, usando `files[].pages` de cada uma. |

**Localizador `epub`:**

```json
{
  "type": "epub",
  "progression": 0.3721,
  "href": "OEBPS/capitulo-07.xhtml",
  "chapterProgression": 0.42,
  "cfi": "/6/14!/4/2/18/1:113",
  "text": { "before": "olhou para o mar e ", "highlight": "pensou na viagem", "after": " que não fez." }
}
```

| Campo | Obrigatório | Descrição |
|---|---|---|
| `href` | sim | Caminho do documento (capítulo) dentro do EPUB, conforme o manifesto. |
| `chapterProgression` | sim | Fração lida desse capítulo, de 0 a 1. |
| `cfi` | não | [EPUB CFI](https://idpf.org/epub/linking/cfi/) para posição exata. |
| `text` | não | Trecho de texto ao redor da posição, para reencontrá-la se o CFI falhar. |

Ordem de uso pelo cliente ao restaurar: `cfi` → `text` → `href` + `chapterProgression` → `progression`.

**Localizador `page`** (PDF, CBZ, CBR):

```json
{
  "type": "page",
  "progression": 0.181,
  "page": 42,
  "pages": 232,
  "pageProgression": 0.0
}
```

| Campo | Obrigatório | Descrição |
|---|---|---|
| `page` | sim | Página atual dentro do arquivo indicado por `fileId`, começando em 1. Em PDF é o índice físico da página, não o rótulo impresso. Numa publicação em partes, a contagem recomeça em 1 em cada parte. |
| `pages` | sim | Total de páginas do arquivo indicado por `fileId`, para detectar se o arquivo mudou. |
| `pageProgression` | não | Fração rolada dentro da página (útil para PDFs com zoom ou webtoons). Padrão: 0. |

**Webtoons (rolagem vertical):** publicações com `readingDirection: "ttb"` usam o mesmo localizador `page`. `page` é a página (imagem) que ocupa o topo da tela e `pageProgression` é quanto dela já passou para cima, de 0 a 1. Para webtoons, o cliente **DEVERIA** sempre enviar `pageProgression`.

**Páginas duplas:** quando o leitor mostra duas páginas lado a lado (comum em mangá e quadrinhos), `page` **DEVE** ser a de **menor número** entre as duas visíveis, independentemente da direção de leitura.

### 6.3 Objeto de progresso

```json
{
  "publicationId": "pub_7Kq…",
  "fileId": "file_A1…",
  "fileSha256": "9b1c…",
  "locator": { "type": "page", "progression": 0.181, "page": 42, "pages": 232 },
  "readAt": "2026-12-05T11:40:03.120Z",
  "deviceId": "dev_01H…",
  "receivedAt": "2026-12-05T11:41:10.004Z"
}
```

| Campo | Quem define | Descrição |
|---|---|---|
| `readAt` | cliente | Momento em que o usuário estava nessa posição, segundo o relógio do dispositivo. Usado para resolver conflitos. |
| `deviceId` | servidor | Dispositivo que enviou (a partir do token). |
| `receivedAt` | servidor | Momento em que o servidor recebeu. Apenas informativo. |

### 6.4 Enviar progresso

```
PUT /progress/{publicationId}
```

```json
{
  "fileId": "file_A1…",
  "fileSha256": "9b1c…",
  "locator": { "type": "page", "progression": 0.181, "page": 42, "pages": 232 },
  "readAt": "2026-12-05T11:40:03.120Z"
}
```

Regras no servidor:

1. Se não existir progresso salvo, ou se `readAt` recebido for **mais novo** que o salvo, o servidor grava e responde `200 OK` com o progresso gravado.
2. Se `readAt` recebido for **igual ou mais antigo**, o servidor **não** grava e responde `409 Conflict` com o progresso atual no corpo. O cliente **DEVERIA** então mover o leitor para essa posição (ou oferecer isso ao usuário, se estiver lendo naquele momento).
3. Se `readAt` estiver mais de 5 minutos no futuro em relação ao relógio do servidor, o servidor **DEVE** substituí-lo por `receivedAt` antes de comparar, para que um relógio adiantado não "trave" a posição.

Quando enviar:

- O cliente **DEVERIA** enviar ao fechar o livro, ao ir para segundo plano e periodicamente durante a leitura (sugestão: no máximo a cada 30 segundos, e apenas se a posição mudou).
- O cliente **NÃO DEVERIA** enviar a cada virada de página.

### 6.5 Ler progresso

| Método | Caminho | Descrição |
|---|---|---|
| `GET` | `/progress/{publicationId}` | Progresso de uma publicação. `404` se não houver. |
| `GET` | `/progress?since={RFC3339}` | Todos os progressos alterados depois da data, para sincronização em lote. Resposta paginada como os feeds. |
| `DELETE` | `/progress/{publicationId}` | Apaga o progresso ("ler de novo do zero"). |

Ao abrir uma publicação, o cliente **DEVERIA** consultar `GET /progress/{publicationId}` antes de mostrar a página, e comparar com a posição local usando a mesma regra do `readAt`.

### 6.6 Uso offline

1. Enquanto offline, o cliente guarda localmente a última posição de cada publicação, com o seu `readAt`.
2. Ao reconectar, envia um `PUT` por publicação alterada. Só a posição mais recente de cada uma precisa ser enviada, não o histórico.
3. Em seguida, chama `GET /progress?since=…` com a data da última sincronização bem-sucedida para receber o que mudou em outros dispositivos.

Como a regra é "o mais recente vence", a ordem dos envios não altera o resultado final.

### 6.7 Mudança de arquivo ou de formato

O localizador salvo pode não servir para o arquivo que o cliente abriu. Casos:

| Situação | Como o cliente detecta | O que fazer |
|---|---|---|
| Mesmo arquivo | `fileId` e `fileSha256` iguais | Usar o localizador exato. |
| Arquivo substituído (ex.: PDF corrigido) | `fileId` igual, `fileSha256` diferente | Tentar o localizador exato; se `page` > total de páginas ou o `href` não existir, usar `progression`. |
| Outro formato da mesma publicação (ex.: salvo no EPUB, abrindo o PDF) | `fileId` diferente e com outro `mediaType` | Usar apenas `progression` para chegar a uma posição aproximada. |
| Outra parte da mesma sequência | `fileId` diferente, mesmo `mediaType`, ambos com `part` | Abrir a parte indicada por `fileId` e usar o localizador exato. |
| Parte removida pelo administrador | `fileId` não existe mais | Usar `progression` sobre a sequência atual. |

> **Suposição:** a conversão entre formatos é aproximada de propósito. Mapear com precisão um CFI de EPUB para uma página de PDF exigiria conhecer o conteúdo dos dois arquivos, o que fica fora desta versão.

### 6.8 Notificações em tempo real (WebSocket)

Disponível quando `features` contém `events`. Permite que um dispositivo saiba, na hora, que a posição mudou em outro dispositivo, sem precisar consultar o servidor.

**Conexão**

```
GET /events
Upgrade: websocket
```

O endereço é `api` com o esquema trocado para `wss://` (ou `ws://` em rede local sem TLS), ex.: `wss://livros.minhacasa.net/api/v0/events`.

**Autenticação**

Como navegadores não permitem enviar o cabeçalho `Authorization` numa conexão WebSocket, o token vai na primeira mensagem:

```json
{ "type": "auth", "token": "pdsl_8f3a…" }
```

- O servidor **DEVE** fechar a conexão com o código `4401` se o token for inválido ou se a mensagem `auth` não chegar em até 10 segundos.
- Se o token for revogado durante a conexão, o servidor **DEVE** fechá-la com `4401`.
- Clientes que conseguem enviar cabeçalhos **PODEM** usar `Authorization: Bearer …` no próprio pedido de upgrade; nesse caso a mensagem `auth` é dispensada.

Após autenticar, o servidor responde:

```json
{ "type": "ready", "deviceId": "dev_01H…", "serverTime": "2026-12-05T12:20:00.000Z" }
```

`serverTime` permite ao cliente estimar a diferença entre o seu relógio e o do servidor.

**Mensagens do servidor**

| `type` | Quando | Conteúdo |
|---|---|---|
| `ready` | Logo após autenticar. | `deviceId`, `serverTime`. |
| `progress.updated` | Um progresso do usuário foi gravado (seção 6.4). | `progress`: objeto de progresso completo (seção 6.3). |
| `progress.deleted` | Um progresso do usuário foi apagado. | `publicationId`, `deviceId`. |

Exemplo:

```json
{
  "type": "progress.updated",
  "progress": {
    "publicationId": "pub_7Kq…",
    "fileId": "file_A1…",
    "fileSha256": "9b1c…",
    "locator": { "type": "page", "progression": 0.19, "page": 44, "pages": 232 },
    "readAt": "2026-12-05T12:19:58.010Z",
    "deviceId": "dev_02J…",
    "receivedAt": "2026-12-05T12:19:58.420Z"
  }
}
```

Regras:

- O servidor **DEVE** enviar os eventos a todas as conexões do mesmo usuário, **exceto** à do dispositivo que causou a mudança.
- O servidor **NÃO DEVE** enviar eventos de outros usuários.
- Um `PUT` recusado com `409` não gera evento, porque nada mudou.
- O cliente **DEVE** ignorar tipos de mensagem que não conhece.

**O que o cliente faz ao receber `progress.updated`**

- Se a publicação não está aberta: atualiza a posição local.
- Se a publicação está aberta neste dispositivo: aplica a regra do `readAt` (seção 6.4). Se a posição recebida for mais recente, o cliente **DEVERIA** perguntar ao usuário antes de mover a página ("Você leu até a página 44 em outro dispositivo. Ir para lá?"), em vez de pular sem aviso.

**Envio de progresso**

O canal WebSocket é só de notificação. O cliente continua enviando a posição por `PUT /progress/{publicationId}` (seção 6.4), que permanece a única forma de gravar progresso.

**Conexão e reconexão**

- O servidor **DEVERIA** enviar *ping* (quadro de controle do WebSocket) a cada 30 segundos; o cliente responde com *pong*, como define a [RFC 6455](https://www.rfc-editor.org/rfc/rfc6455).
- Se a conexão cair, o cliente **DEVERIA** reconectar com espera exponencial (1 s, 2 s, 4 s… até 60 s).
- Eventos ocorridos enquanto o cliente estava desconectado **não** são reenviados. Após reconectar e receber `ready`, o cliente **DEVE** chamar `GET /progress?since=…` (seção 6.5) para recuperar o que perdeu.
- O cliente **PODE** manter a conexão fechada quando estiver em segundo plano, para poupar bateria, e reconectar ao voltar.

> **Suposição:** os eventos nesta versão cobrem apenas progresso. Mudanças no catálogo (novas publicações, metadados) não geram eventos.

---

## 7. Versionamento

- A versão do protocolo aparece em `/.well-known/pdsl` (`pdsl`) e no caminho da API (`/api/v0`).
- Mudanças compatíveis (novos campos, novos endpoints opcionais) não mudam o caminho.
- Mudanças incompatíveis exigem novo caminho (`/api/v1`). O servidor **PODE** manter versões antigas em paralelo.
- Enquanto a versão for `0.x`, mudanças incompatíveis podem acontecer sem aviso.

---

## 8. Erros

Exemplo:

```json
{
  "type": "https://pdsl.dev/errors/stale-progress",
  "title": "Existe uma posição mais recente",
  "status": 409,
  "detail": "Outro dispositivo salvou uma posição depois desta.",
  "current": { "...": "objeto de progresso atual" }
}
```

| Status | Quando |
|---|---|
| `400` | JSON inválido ou campo obrigatório ausente. |
| `401` | Token ausente, inválido ou revogado. |
| `403` | Conta sem permissão (ex.: registro fechado). |
| `404` | Publicação, arquivo ou progresso inexistente. |
| `409` | Progresso enviado é mais antigo que o salvo (seção 6.4). |
| `416` | `Range` inválido no download. |
| `429` | Limite de requisições excedido; o servidor **DEVERIA** enviar `Retry-After`. |

> **Suposição:** o domínio `pdsl.dev` nos `type` é apenas ilustrativo.

---

## 9. Segurança

- Senhas **DEVEM** ser guardadas com hash lento e salt (ex.: Argon2id ou bcrypt).
- Tokens **DEVEM** ter pelo menos 128 bits de aleatoriedade e ser guardados no servidor como hash.
- O servidor **DEVERIA** limitar tentativas de login por conta e por IP.
- O progresso de um usuário **NÃO DEVE** ser visível para outros usuários do mesmo servidor.
- Todo o catálogo (feeds, busca, metadados, capas e downloads) **DEVE** exigir autenticação. Não existe catálogo público no PDSL; apenas `/.well-known/pdsl`, `POST /accounts` e `POST /sessions` são acessíveis sem token.

---

## 10. Suposições feitas neste rascunho

Decisões que não foram discutidas e que eu tomei para o texto andar. Todas podem mudar.

1. **HTTP + JSON**, com documento de descoberta em `/.well-known/pdsl`.
2. **Login por usuário e senha**, gerando um token por dispositivo (seção 3).
3. **Um progresso por publicação**, não por arquivo. Se o usuário lê o EPUB e o PDF do mesmo livro, os dois compartilham a posição (de forma aproximada, seção 6.7).
4. **"Mais recente" significa o momento da leitura no dispositivo (`readAt`)**, não o momento em que o servidor recebeu. Isso faz a leitura offline funcionar corretamente, com proteção contra relógios adiantados.
5. **Página em PDF é o índice físico**, não o número impresso.
6. **Ordem das páginas de CBZ/CBR por ordem natural do nome do arquivo**, ignorando `ComicInfo.xml`.
7. **Mangá se diferencia apenas pelo metadado `readingDirection`**, definido pelo administrador.
8. **Em páginas duplas, vale a página de menor número.**

---

## 11. Decisões confirmadas

1. **Catálogo só com login** (Leticia, 2026-12-05): não há catálogo público; todo acesso ao catálogo exige uma conta no servidor (seção 9).
2. **Upload fora do protocolo** (Leticia, 2026-12-05): o PDSL não define envio de arquivos pelo cliente. Adicionar, editar e remover publicações é responsabilidade da interface de administração de cada servidor (seção 4.8).
3. **Recuperação de senha fora do protocolo** (Leticia, 2026-12-05): cada servidor define como o usuário recupera ou troca a senha (seção 3.4).
4. **Notificações em tempo real via WebSocket** (Leticia, 2026-12-05): o servidor avisa os outros dispositivos do usuário quando a posição muda (seção 6.8).
5. **Webtoons usam o localizador `page`** (Leticia, 2026-12-05): `readingDirection: "ttb"` com `page` + `pageProgression` basta; não há localizador próprio para rolagem contínua (seção 6.2).
6. **Sem histórico de posições** (Leticia, 2026-12-05): o servidor guarda apenas a última posição de cada publicação (seção 6.1).
7. **"O mais recente vence" vale também para o futuro** (Leticia, 2026-12-05): quando marcadores, destaques e status de leitura forem incluídos em versões futuras, a mesma regra de conflito será usada para eles.
8. **Sem ponte para OPDS por enquanto** (Leticia, 2026-12-05): esta versão não expõe o catálogo como feed OPDS. O assunto pode voltar em versões futuras (seção 1.2).
9. **Mangá em arquivo único ou um arquivo por capítulo** (Leticia, 2026-12-05): o servidor deve suportar as duas formas (seção 4.5).

---

## 12. Questões em aberto

1. **Nome do domínio e registro dos tipos de erro** (`pdsl.dev` é provisório).
