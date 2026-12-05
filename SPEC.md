# PDSL — Protocolo de Distribuição e Sincronização de Leitura

**Versão:** 0.2 (rascunho)
**Status:** Rascunho para discussão. Nada aqui é estável.
**Data:** 2026-12-05
**Versão anterior:** 0.1. As mudanças, incluindo as incompatíveis, estão na seção 15.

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
- Sincronização de **marcadores, destaques e notas** (seção 7). *Novo na 0.2.*
- **Séries** com volumes ordenados (seção 4.9). *Novo na 0.2.*
- **Identificadores externos** (ISBN, AniList, MangaDex e outros) para casar metadados entre servidores (seção 4.10). *Novo na 0.2.*
- **Busca com filtros** e paginação por cursor em todas as listas (seções 4.2 e 4.3). *Ampliado na 0.2.*
- **Eventos de catálogo** (publicações e capítulos novos), em tempo real e por consulta, para os apps avisarem o leitor (seções 4.11 e 8). *Novo na 0.2.*

Fora do escopo (por enquanto):

- Status de leitura (quero ler, lendo, lido), estatísticas de leitura e coleções ou prateleiras do usuário.
- Preferências do leitor sincronizadas entre dispositivos.
- Notificações *push* pelo servidor (FCM, UnifiedPush, Web Push). Os apps descobrem novidades pelo WebSocket ou por consulta periódica (seção 8.7).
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
| **Série** | Conjunto ordenado de publicações (volumes) de uma mesma obra, como os volumes de um mangá ou os livros de uma saga. |
| **Anotação** | Marcador, destaque ou nota que um usuário criou numa publicação (seção 7). |
| **Marcador** | Anotação que marca um ponto do texto ou uma página, para voltar a ele depois. |
| **Destaque** | Anotação que marca um trecho (seleção de texto ou região de página), com cor e nota opcional. |
| **Nota** | Anotação com texto do usuário presa a um ponto, sem trecho destacado. |
| **Lápide** | Registro que o servidor guarda de algo apagado, para que os outros dispositivos fiquem sabendo da exclusão. |
| **Identificador externo** | Código de um sistema de fora (ISBN, AniList, MangaDex…) que identifica a mesma obra em qualquer servidor. |

### 1.4 Convenções gerais

- Transporte: HTTP/1.1 ou superior. O servidor **DEVE** aceitar HTTPS e **NÃO DEVERIA** aceitar autenticação por HTTP sem TLS fora de redes locais.
- Corpo das mensagens: JSON (`application/json`, UTF-8).
- Datas: [RFC 3339](https://www.rfc-editor.org/rfc/rfc3339) em UTC com milissegundos, ex.: `2026-12-05T11:47:12.345Z`.
- Identificadores: strings opacas geradas pelo servidor. O cliente **NÃO DEVE** interpretar o seu conteúdo.
- Campos desconhecidos **DEVEM** ser ignorados pelo cliente e pelo servidor, para permitir evolução do protocolo.
- Erros seguem *Problem Details* ([RFC 9457](https://www.rfc-editor.org/rfc/rfc9457)), com `Content-Type: application/problem+json` (ver seção 10).
- Todo `href` devolvido pelo servidor (navegação, capas, arquivos, `page.next`) é um caminho relativo a `api` (seção 2), começando com `/`. O cliente monta a URL concatenando `api` e o `href`. *Esclarecimento na 0.2.*
- Toda lista longa é paginada por cursor, da forma descrita na seção 4.2.
- Parâmetros de consulta marcados como **repetíveis** podem aparecer mais de uma vez (ex.: `format=a&format=b`).

---

## 2. Descoberta

O cliente recebe do usuário apenas o endereço do servidor (ex.: `https://livros.minhacasa.net`). A partir dele, busca o documento de descoberta:

```
GET /.well-known/pdsl
```

Resposta:

```json
{
  "pdsl": "0.2",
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
  "features": ["search", "progress", "events", "annotations", "series", "catalog-events"],
  "search": {
    "filters": ["q", "author", "series", "seriesId", "language", "format", "identifier"],
    "sort": ["relevance", "title", "added", "published", "series"]
  },
  "limits": {
    "pageSize": 100,
    "annotationNote": 10000,
    "annotationText": 4000
  }
}
```

| Campo | Obrigatório | Descrição |
|---|---|---|
| `pdsl` | sim | Versão do protocolo implementada, no formato `MAJOR.MINOR` (ex.: `0.2`). |
| `name` | não | Nome legível da instância. |
| `api` | sim | URL base de todos os endpoints a seguir. |
| `auth.methods` | sim | Métodos de login aceitos. Nesta versão, apenas `password`. |
| `auth.registration` | sim | `open` (qualquer um cria conta), `invite` (precisa de convite) ou `closed` (só o administrador cria contas). |
| `formats` | sim | Tipos de mídia que o servidor pode entregar. |
| `features` | sim | Capacidades opcionais (tabela abaixo). |
| `search` | se `features` contém `search` | Filtros e ordenações de busca que o servidor aceita (seção 4.3). *Novo na 0.2.* |
| `limits.pageSize` | não | Maior `size` aceito nas listas paginadas (seção 4.2). Padrão: 100. *Novo na 0.2.* |
| `limits.annotationNote` | não | Maior tamanho, em caracteres, do campo `note` de uma anotação. Padrão: 10000. *Novo na 0.2.* |
| `limits.annotationText` | não | Maior tamanho, em caracteres, do trecho `text.highlight` de uma anotação. Padrão: 4000. *Novo na 0.2.* |

Capacidades (`features`):

| Valor | Desde | O que o servidor oferece |
|---|---|---|
| `search` | 0.1 | Busca no catálogo (seção 4.3). |
| `progress` | 0.1 | Sincronização da posição de leitura (seção 6). |
| `events` | 0.1 | Canal WebSocket de eventos (seção 8). |
| `annotations` | 0.2 | Marcadores, destaques e notas (seção 7). Se `events` também estiver presente, o tópico `annotations` do WebSocket existe. |
| `series` | 0.2 | Séries como objetos com `id` e os endpoints `/series` (seção 4.9). |
| `catalog-events` | 0.2 | Histórico de mudanças do catálogo (seção 4.11) e, se `events` também estiver presente, o tópico `catalog` do WebSocket. |

### 2.1 Negociação de versão e capacidades

*Novo na 0.2.*

- O cliente **DEVE** ler `pdsl` e `features` antes de usar qualquer recurso opcional, e **NÃO DEVE** chamar endpoints de uma capacidade que não está em `features`.
- Um servidor que não implementa um endpoint de capacidade ausente **DEVE** responder `404`.
- O cliente **DEVE** aceitar servidores com o mesmo `MAJOR` e qualquer `MINOR`. Enquanto `MAJOR` for `0`, o cliente **DEVERIA** avisar o usuário quando o `MINOR` do servidor for maior que o mais novo que ele conhece, porque mudanças incompatíveis ainda podem acontecer (seção 9).
- O cliente **DEVERIA** reler `/.well-known/pdsl` a cada abertura do app (ou no máximo uma vez por dia), porque o servidor pode ter sido atualizado.
- Um servidor 0.2 continua atendendo clientes 0.1: todos os campos e endpoints novos são adicionais, e as mudanças incompatíveis da seção 15.2 só afetam casos de borda.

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

Os demais feeds (por autor, série, coleção, gênero) são livres e descobertos pela navegação. Quando `features` contém `series`, o servidor **DEVERIA** oferecer na raiz um link para a lista de séries (seção 4.9).

### 4.2 Paginação

*Ampliada na 0.2. Vale para todas as listas paginadas: feeds, busca, `/series`, `/series/{seriesId}/publications`, `/progress`, `/annotations` e `/catalog/changes`.*

A paginação usa cursor opaco:

```
GET /catalog/recent?size=50
GET /catalog/recent?cursor=eyJrIjoiMjAyNi0xMS0zMCJ9&size=50
```

Parâmetros:

| Parâmetro | Descrição |
|---|---|
| `cursor` | Valor opaco tirado de `page.next`. Ausente na primeira página. |
| `size` | Itens por página, inteiro a partir de 1. Padrão: 50. Acima de `limits.pageSize` (seção 2), o servidor usa `limits.pageSize` sem erro. Valor não inteiro ou menor que 1 gera `400`. |

Toda resposta paginada traz o objeto `page`:

```json
"page": { "size": 50, "next": "/catalog/recent?cursor=eyJrIjoiMjAyNi0xMS0zMCJ9&size=50", "total": 812 }
```

| Campo | Obrigatório | Descrição |
|---|---|---|
| `page.size` | sim | Tamanho de página usado de fato. |
| `page.next` | sim | `href` da próxima página, ou `null` no fim. Já inclui todos os filtros e a ordenação do pedido original. |
| `page.total` | não | Total de itens da lista inteira, se o servidor souber calcular sem custo alto. |

Regras:

- O cliente **DEVE** seguir `page.next` exatamente como recebido. Ele **NÃO DEVE** montar cursores nem alterar filtros no meio da paginação; para mudar um filtro, recomeça da primeira página.
- Uma página pode ter menos de `size` itens sem ser a última. O fim é indicado apenas por `next: null`.
- O servidor **DEVERIA** usar paginação por chave (*keyset*), e não por deslocamento, para que itens incluídos ou removidos durante a navegação não causem itens repetidos nem pulados. Mesmo assim, o cliente **DEVE** tolerar itens repetidos, descartando pelo `id`.
- O servidor **DEVE** desempatar a ordenação por `id`, para que a ordem seja total e estável.
- Um cursor **DEVERIA** continuar válido por pelo menos 1 hora. Cursor inválido ou expirado gera `400` com `type` `…/invalid-cursor` (seção 10); o cliente então recomeça da primeira página.

### 4.2.1 Listas incrementais (`since` e `until`)

*Novo na 0.2.* Algumas listas servem para um dispositivo buscar só o que mudou desde a última sincronização: `GET /progress` (seção 6.5), `GET /annotations` (seção 7.5) e `GET /catalog/changes` (seção 4.11). Elas seguem as mesmas regras:

- `since` é uma data RFC 3339 e é comparada com o **relógio do servidor** (`receivedAt`, `deletedAt` ou `at`, conforme a lista), nunca com datas informadas pelo cliente. A comparação é estrita: entram os itens com data **maior** que `since`.
- A resposta traz `until`, também em horário do servidor, igual em todas as páginas da mesma consulta. Depois de ler **a última página** sem erro, o cliente guarda `until` e o usa como `since` na próxima sincronização. O cliente **NÃO DEVE** usar o próprio relógio para montar `since`.
- O servidor **DEVE** incluir na consulta todos os itens com data maior que `since` e menor ou igual a `until`, e **DEVE** garantir que nenhuma mudança gravada depois da resposta receba data menor ou igual a `until` (por exemplo, atribuindo a data dentro da mesma transação de escrita, com escritas serializadas).
- As páginas seguem a seção 4.2, em ordem crescente de data e depois por `id`.
- O servidor guarda lápides (registros de exclusão) por um tempo. Se ele já descartou registros mais novos que `since`, responde `410 Gone` com `type` `…/since-too-old` (seção 10), e o cliente faz uma sincronização completa (o mesmo pedido, sem `since`). O servidor **DEVERIA** guardar lápides e mudanças por pelo menos 180 dias.

### 4.3 Busca

*Ampliada na 0.2.* Disponível quando `features` contém `search`.

```
GET /catalog/search?q=berserk&format=application/pdf&format=application/vnd.comicbook%2Bzip&language=pt&sort=series
```

| Parâmetro | Repetível | Descrição |
|---|---|---|
| `q` | não | Texto livre. É dividido em termos por espaços; cada termo precisa aparecer (como trecho) no título, subtítulo, nome de um autor, nome da série ou valor de um identificador. |
| `author` | sim | Nome exato de um autor (`authors[].name`). |
| `series` | sim | Nome exato de uma série (`series.name`). Mantido da 0.1; prefira `seriesId`. |
| `seriesId` | sim | `id` de uma série (seção 4.9). Exige a capacidade `series`. |
| `language` | sim | Etiqueta de idioma [BCP 47](https://www.rfc-editor.org/info/bcp47). Casa por prefixo de subetiquetas: `pt` encontra `pt` e `pt-BR`; `pt-BR` encontra só `pt-BR`. |
| `format` | sim | Tipo de mídia. Encontra publicações com pelo menos um arquivo desse tipo. |
| `identifier` | sim | `esquema:valor` (ex.: `isbn:9788573517893`, `anilist:30002`). Encontra publicações com esse identificador, ou cuja série tem esse identificador (seção 4.10). |
| `sort` | não | Ordenação (tabela abaixo). |

Combinação dos filtros:

- O mesmo parâmetro repetido funciona como **OU** (`format=A&format=B`: arquivo em A ou em B).
- Parâmetros diferentes funcionam como **E** (`language=pt&format=A`: em português e com arquivo em A).
- Parâmetro com valor vazio é ignorado. Sem nenhum filtro, a busca devolve o catálogo inteiro.
- Todas as comparações de texto (`q`, `author`, `series`) **DEVEM** ignorar maiúsculas e minúsculas e **DEVERIAM** ignorar acentos (`sao` encontra `São`). `language` ignora maiúsculas e minúsculas. `format` é comparado exatamente.
- O valor de `identifier` passa pela mesma normalização da seção 4.10 antes da comparação. Esquema desconhecido não gera erro; apenas não encontra nada.

Ordenações (`sort`):

| Valor | Ordem |
|---|---|
| `relevance` | Mais relevantes primeiro, segundo critério do servidor. Só faz sentido com `q`; sem `q`, equivale a `title`. Padrão quando há `q`. |
| `title` | Título em ordem natural (`Vol 2` antes de `Vol 10`), crescente. Padrão quando não há `q`. |
| `added` | Data de inclusão no servidor (`addedAt`), da mais nova para a mais antiga. |
| `published` | Data de publicação (`published`), da mais nova para a mais antiga; sem data vão para o fim. |
| `series` | Nome da série, depois `series.position` crescente; publicações sem série vão para o fim, por título. |

- O servidor **DEVE** aceitar todos os filtros e ordenações listados em `search.filters` e `search.sort` da descoberta (seção 2). Um servidor 0.2 com a capacidade `search` **DEVE** aceitar pelo menos `q`, `author`, `series`, `language`, `format` e `sort` com `title` e `added`.
- O cliente **NÃO DEVERIA** usar filtros fora de `search.filters`. O servidor **DEVE** ignorar parâmetros que não conhece, como em qualquer endpoint, e **DEVE** responder `400` a um valor de `sort` que não conhece.

A resposta é um feed (seção 4.1), com `navigation` vazio, paginado como na seção 4.2.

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
  "series": { "id": "ser_Bz9…", "name": "Berserk", "position": 1 },
  "language": "pt-BR",
  "publisher": "Panini",
  "published": "2005-03-01",
  "description": "…",
  "subjects": ["Mangá", "Fantasia sombria"],
  "identifiers": [
    { "scheme": "isbn", "value": "9788573517893" },
    { "scheme": "openlibrary", "value": "OL24275237M" }
  ],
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
| `series` | objeto | Série a que a publicação pertence, se houver (seção 4.9). Uma publicação pertence a no máximo uma série. |
| `series.id` | string | `id` da série. **DEVE** existir quando `features` contém `series`. *Novo na 0.2.* |
| `series.name` | string | Nome da série. Obrigatório quando `series` existe. |
| `series.position` | número | Posição do volume na série. Pode ser decimal (ex.: `10.5` para um volume extra). Opcional: um volume sem número fica no fim da ordem (seção 4.9). |
| `identifiers` | lista | Identificadores externos da publicação, normalizados conforme a seção 4.10. |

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

### 4.9 Séries

*Novo na 0.2.* Disponível quando `features` contém `series`.

Uma série agrupa publicações (volumes) em ordem. Criar séries e escolher a posição de cada volume é tarefa da administração do servidor (seção 4.8). Cada publicação pertence a no máximo uma série, indicada no campo `series` da publicação (seção 4.4).

**Objeto de série**

```json
{
  "id": "ser_Bz9…",
  "name": "Berserk",
  "description": "…",
  "authors": [{ "name": "Kentaro Miura", "role": "author" }],
  "language": "pt-BR",
  "status": "ongoing",
  "totalVolumes": 42,
  "publicationCount": 41,
  "identifiers": [
    { "scheme": "anilist", "value": "30002" },
    { "scheme": "mangadex", "value": "801513ba-a712-498c-8f57-cae55b38cc92" }
  ],
  "cover": {
    "href": "/series/ser_Bz9…/cover",
    "thumbnail": "/series/ser_Bz9…/cover?size=thumb"
  },
  "addedAt": "2026-11-30T18:02:00.000Z",
  "updatedAt": "2026-12-05T09:12:44.210Z"
}
```

| Campo | Obrigatório | Descrição |
|---|---|---|
| `id` | sim | Identificador opaco da série. |
| `name` | sim | Nome da série. Não é único: duas séries diferentes podem ter o mesmo nome (ex.: edições em idiomas diferentes). |
| `description` | não | Sinopse da série. |
| `authors` | não | Autores da série, no mesmo formato da publicação. |
| `language` | não | Idioma (BCP 47), quando todos os volumes forem do mesmo idioma. |
| `status` | não | Situação da obra: `ongoing` (em andamento), `completed` (concluída), `hiatus` (em pausa) ou `cancelled` (cancelada). Ausente quando desconhecida. O cliente trata valores que não conhece como desconhecidos. |
| `totalVolumes` | não | Total de volumes que a obra tem ou terá, se conhecido. Pode ser maior que `publicationCount` quando faltam volumes no servidor. |
| `publicationCount` | sim | Quantas publicações do servidor estão na série. |
| `identifiers` | não | Identificadores externos da obra como um todo (seção 4.10). |
| `cover` | não | Capa da série. O servidor **DEVERIA** usar a capa do primeiro volume quando não houver capa própria. Mesmas regras da seção 4.7. |
| `addedAt` | sim | Quando a série foi criada no servidor. |
| `updatedAt` | sim | Última mudança nos dados da série **ou** na lista de volumes (volume incluído, removido ou com posição alterada). |

**Ordem dos volumes**

O servidor e os clientes ordenam as publicações de uma série assim:

1. `series.position` crescente (comparação numérica: `2` antes de `10`, `10` antes de `10.5`);
2. publicações sem `position` vão para o fim;
3. empates são desfeitos pelo título em ordem natural, depois por `addedAt` e por fim por `id`.

**Endpoints**

| Método | Caminho | Resposta |
|---|---|---|
| `GET` | `/series` | Lista de séries, paginada (seção 4.2): `{ "series": [ … ], "page": { … } }`. |
| `GET` | `/series/{seriesId}` | Objeto de série. `404` se não existir. |
| `GET` | `/series/{seriesId}/publications` | Feed (seção 4.1) com as publicações da série, na ordem acima. `id` do feed: `series:{seriesId}`; `title`: nome da série. |
| `GET` | `/series/{seriesId}/cover?size=thumb\|full` | Imagem da capa (seção 4.7). |

Parâmetros de `GET /series`:

| Parâmetro | Repetível | Descrição |
|---|---|---|
| `q` | não | Trecho do nome da série, com as mesmas regras de comparação da busca (seção 4.3). |
| `identifier` | sim | `esquema:valor`, comparado com `identifiers` da série (seção 4.10). |
| `language` | sim | Mesmo casamento por prefixo da busca. |
| `sort` | não | `name` (nome em ordem natural, padrão) ou `updated` (`updatedAt`, da mais nova para a mais antiga). Outro valor gera `400`. |

**Próximo volume**

Ao terminar uma publicação que tem `series`, o cliente **DEVERIA** oferecer a próxima publicação da série, na ordem acima, buscando `GET /series/{seriesId}/publications`. Isso vale além da sequência de partes de uma mesma publicação (seção 4.5).

Sem a capacidade `series`, o campo `series` da publicação traz apenas `name` e `position`, como na 0.1, e o cliente agrupa volumes pelo nome.

### 4.10 Identificadores externos

*Novo na 0.2.* Identificadores externos permitem reconhecer a mesma obra em servidores diferentes, buscar metadados em serviços públicos e migrar progresso e anotações entre servidores. Aparecem em `identifiers` da publicação (seção 4.4) e da série (seção 4.9), como lista de objetos `{ "scheme": "…", "value": "…" }`.

**Esquemas registrados**

O servidor **DEVE** guardar e devolver os valores na forma normalizada abaixo. A normalização sempre começa removendo espaços no início e no fim.

| `scheme` | Identifica | Forma normalizada | Exemplo | Página (para exibir) |
|---|---|---|---|---|
| `isbn` | publicação | ISBN-13 só com dígitos. ISBN-10 é convertido para ISBN-13 (prefixo `978` e novo dígito verificador). Hífens e espaços são removidos. Valor com dígito verificador errado é inválido. | `9788573517893` | — |
| `issn` | série (periódicos) | `NNNN-NNNC`, com `X` maiúsculo. | `0028-0836` | — |
| `asin` | publicação | 10 caracteres, maiúsculos. | `B00ABCDE12` | `https://www.amazon.com/dp/{v}` |
| `doi` | publicação | Minúsculo, sem o prefixo `https://doi.org/` ou `doi:`. | `10.1000/xyz123` | `https://doi.org/{v}` |
| `openlibrary` | publicação | Identificador de edição (`OL…M`) ou de obra (`OL…W`), maiúsculo. | `OL24275237M` | `https://openlibrary.org/books/{v}` (edição) |
| `google-books` | publicação | ID do volume, sem alterar maiúsculas. | `zyTCAlFPjgYC` | `https://books.google.com/books?id={v}` |
| `goodreads` | publicação | Número do livro, só dígitos. | `2767052` | `https://www.goodreads.com/book/show/{v}` |
| `anilist` | série | ID numérico da mídia, só dígitos. | `30002` | `https://anilist.co/manga/{v}` |
| `myanimelist` | série | ID numérico do mangá, só dígitos. | `2` | `https://myanimelist.net/manga/{v}` |
| `mangadex` | série | UUID do título, minúsculo, com hífens. | `801513ba-a712-498c-8f57-cae55b38cc92` | `https://mangadex.org/title/{v}` |
| `mangaupdates` | série | ID numérico da série na API do MangaUpdates, só dígitos. | `55099564912` | — |
| `kitsu` | série | ID numérico, só dígitos. | `40` | `https://kitsu.app/manga/{v}` |
| `comicvine` | série ou publicação | `4050-N` para volume (série) e `4000-N` para edição (publicação). | `4050-18166` | `https://comicvine.gamespot.com/x/{v}/` |

Regras:

- `scheme` é sempre minúsculo, com letras ASCII, dígitos e hífen. O servidor **DEVE** converter para minúsculo ao gravar.
- Esquemas privados de uma implementação **DEVEM** começar com `x-` (ex.: `x-calibre`). O cliente ignora esquemas que não conhece.
- Uma publicação ou série **PODE** ter mais de um valor do mesmo esquema (ex.: ISBN da edição impressa e do e-book).
- Identificadores de obra (`anilist`, `myanimelist`, `mangadex`, `mangaupdates`, `kitsu`, `comicvine` de volume, `issn`) **DEVERIAM** ficar na série. Se a publicação não tem série (ex.: um mangá inteiro numa única publicação em partes, seção 4.5), eles **PODEM** ficar na própria publicação.
- O servidor **NÃO DEVERIA** aceitar valores que não seguem a forma normalizada de um esquema registrado, depois de tentar normalizá-los. Como os metadados são editados pela administração do servidor (seção 4.8), essa validação acontece lá.
- O protocolo não garante unicidade: duas publicações do mesmo servidor podem ter o mesmo identificador (ex.: duplicatas).
- A coluna "Página" serve só para o cliente montar um link para o usuário. O PDSL não exige que servidor nem cliente consultem esses serviços.

**Reconhecer a mesma obra em outro servidor**

Um cliente que precisa casar publicações de servidores diferentes (ex.: migrar o progresso) **DEVERIA** considerar que são a mesma publicação quando:

1. compartilham pelo menos um identificador de publicação (`isbn`, `asin`, `doi`, `openlibrary`, `google-books`, `goodreads` ou `comicvine` de edição); ou
2. as séries compartilham um identificador de obra **e** as publicações têm o mesmo `series.position`.

Para buscar no outro servidor, o cliente usa `GET /catalog/search?identifier=…` (seção 4.3) ou `GET /series?identifier=…` (seção 4.9).

### 4.11 Mudanças no catálogo

*Novo na 0.2.* Disponível quando `features` contém `catalog-events`.

Permite que um cliente descubra publicações novas, capítulos novos e alterações sem baixar o catálogo de novo. É a base das notificações nos apps (seção 8.7): o WebSocket entrega as mudanças na hora enquanto o app está aberto, e este endpoint recupera o que aconteceu enquanto ele estava fechado.

```
GET /catalog/changes?since=2026-12-04T22:10:00.000Z
```

```json
{
  "changes": [
    {
      "id": "chg_000812",
      "at": "2026-12-05T09:12:44.210Z",
      "type": "publication.updated",
      "publication": { "id": "pub_7Kq…", "title": "Berserk", "series": { "id": "ser_Bz9…", "name": "Berserk", "position": 1 }, "…": "…" },
      "fields": ["files"],
      "newParts": [
        { "fileId": "file_C3…", "mediaType": "application/pdf", "part": { "index": 3, "number": 3, "title": "O Guardião do Mal" } }
      ]
    }
  ],
  "until": "2026-12-05T12:00:00.000Z",
  "page": { "size": 50, "next": null }
}
```

As regras de `since`, `until`, paginação e `410` são as da seção 4.2.1, com a data `at`. **Sem `since`**, a resposta traz `changes` vazio e apenas `until`: é assim que um cliente novo marca o ponto de partida, sem receber o histórico inteiro como novidade.

**Objeto de mudança**

| Campo | Presente em | Descrição |
|---|---|---|
| `id` | todos | Identificador opaco da mudança. |
| `at` | todos | Quando a mudança aconteceu, no relógio do servidor. |
| `type` | todos | `publication.added`, `publication.updated` ou `publication.removed`. O cliente ignora tipos que não conhece. |
| `publication` | `added`, `updated` | Publicação no formato das listas (seção 4.4), como estava no momento da mudança. |
| `fields` | `updated` | O que mudou: lista com `metadata` (título, autores, série, identificadores e demais metadados), `files` (arquivos incluídos, removidos ou substituídos) e/ou `cover`. |
| `newParts` | `updated` | Arquivos-parte (seção 4.5, forma B) incluídos nessa mudança, com `fileId`, `mediaType` e `part`. Ausente ou vazio se nenhuma parte foi incluída. É o que indica um **capítulo novo**. |
| `publicationId` | `removed` | Publicação removida. |

Regras para o servidor:

- Incluir uma publicação gera `publication.added`. Uma publicação já criada com vários arquivos gera um único `publication.added`, e não um `updated` por arquivo.
- Incluir arquivos-parte numa publicação existente gera `publication.updated` com `files` em `fields` e as partes em `newParts`.
- Várias alterações seguidas na mesma publicação (ex.: uma importação que inclui dez capítulos de uma vez) **DEVERIAM** ser agrupadas numa única mudança, juntando `fields` e `newParts`, desde que aconteçam num intervalo de até 60 segundos e o evento ainda não tenha sido entregue a nenhum cliente. O servidor **PODE** atrasar a entrega em até 60 segundos para agrupar.
- Mudar a série de uma publicação ou a sua posição gera `publication.updated` com `metadata`.
- Mudanças de séries em si (nome, sinopse) não geram eventos nesta versão; o cliente vê `updatedAt` da série mudar.
- Como o catálogo é o mesmo para todos os usuários (seção 11), as mudanças do catálogo são as mesmas para todas as contas.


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
| `href` | sim | Caminho do documento (capítulo) dentro do EPUB, a partir da raiz do arquivo ZIP e sem fragmento (ex.: `OEBPS/capitulo-07.xhtml`). *Esclarecido na 0.2.* |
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
| `GET` | `/progress?since={RFC3339}` | Progressos gravados e apagados depois da data, para sincronização em lote (abaixo). |
| `DELETE` | `/progress/{publicationId}` | Apaga o progresso ("ler de novo do zero"). Resposta `204 No Content`; `404` se não houver progresso. |

Ao abrir uma publicação, o cliente **DEVERIA** consultar `GET /progress/{publicationId}` antes de mostrar a página, e comparar com a posição local usando a mesma regra do `readAt`.

**Lista de progressos**

*Formato fixado na 0.2.* `GET /progress` é uma lista incremental (seção 4.2.1) comparada com `receivedAt` e `deletedAt`, paginada como na seção 4.2:

```json
{
  "progress": [
    {
      "publicationId": "pub_7Kq…",
      "fileId": "file_A1…",
      "fileSha256": "9b1c…",
      "locator": { "type": "page", "progression": 0.181, "page": 42, "pages": 232 },
      "readAt": "2026-12-05T11:40:03.120Z",
      "deviceId": "dev_01H…",
      "receivedAt": "2026-12-05T11:41:10.004Z"
    }
  ],
  "deleted": [
    { "publicationId": "pub_9Xa…", "deviceId": "dev_02J…", "deletedAt": "2026-12-05T10:02:31.550Z" }
  ],
  "until": "2026-12-05T12:00:00.000Z",
  "page": { "size": 50, "next": null }
}
```

| Campo | Descrição |
|---|---|
| `progress` | Objetos de progresso (seção 6.3) com `receivedAt` maior que `since`. Sem `since`, todos os progressos do usuário. |
| `deleted` | Lápides de progressos apagados com `DELETE` depois de `since`: `publicationId`, `deviceId` (quem apagou) e `deletedAt` (relógio do servidor). Vem completo na **primeira página** e vazio nas seguintes. Sem `since`, é sempre vazio. *Novo na 0.2; já enviado pelo servidor de referência.* |
| `until` | Ponto de partida da próxima sincronização (seção 4.2.1). *Novo na 0.2.* |
| `page` | Paginação (seção 4.2). |

Regras:

- Uma mesma publicação pode aparecer em `progress` e em `deleted` (apagado e depois lido de novo). Vale o registro com a data de servidor mais nova: `receivedAt` do progresso ou `deletedAt` da lápide.
- Ao gravar um progresso novo numa publicação, o servidor **PODE** descartar a lápide anterior dela.
- Ao receber uma lápide, o cliente apaga a posição local da publicação, a não ser que tenha uma posição local ainda não enviada com `readAt` mais novo que `deletedAt`; nesse caso, ele a envia com `PUT`.

### 6.6 Uso offline

1. Enquanto offline, o cliente guarda localmente a última posição de cada publicação, com o seu `readAt`.
2. Ao reconectar, envia um `PUT` por publicação alterada. Só a posição mais recente de cada uma precisa ser enviada, não o histórico.
3. Em seguida, chama `GET /progress?since=…` com o `until` da última sincronização bem-sucedida (seção 4.2.1) para receber o que mudou em outros dispositivos.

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

### 6.8 Notificações em tempo real

Movida para a seção 8 na versão 0.2.

---

## 7. Marcadores, destaques e notas

*Novo na 0.2.* Disponível quando `features` contém `annotations`.

### 7.1 Modelo

- Uma **anotação** pertence a um usuário, a uma publicação e a um arquivo dessa publicação (`fileId`), porque o seu localizador só faz sentido no arquivo em que foi criada (como na seção 6.1).
- Há três tipos (`kind`): `bookmark` (marcador), `highlight` (destaque) e `note` (nota).
- O `id` é gerado pelo **cliente**, para que anotações possam ser criadas offline sem esperar o servidor. É um UUID ([RFC 9562](https://www.rfc-editor.org/rfc/rfc9562)) em minúsculas; a versão 7 é recomendada. O `id` é único dentro da conta do usuário.
- A regra de conflito é **o mais recente vence**, aplicada à anotação inteira (não campo a campo), comparando o `updatedAt` informado pelo cliente (seção 7.3).
- Apagar é uma alteração como outra qualquer: o cliente grava a anotação com `deleted: true`. O servidor guarda essa lápide, para que os outros dispositivos fiquem sabendo (seção 7.5).
- O servidor **DEVE** manter as anotações do usuário mesmo quando a publicação ou o arquivo forem removidos do catálogo. O cliente as mostra como "publicação indisponível".

### 7.2 Objeto de anotação

Destaque num EPUB:

```json
{
  "id": "0193a4f2-7c1e-7b4a-9f0e-2d3c4b5a6f70",
  "publicationId": "pub_Lx2…",
  "fileId": "file_E1…",
  "fileSha256": "41aa…",
  "kind": "highlight",
  "locator": {
    "type": "epub",
    "progression": 0.3712,
    "href": "OEBPS/capitulo-07.xhtml",
    "chapterProgression": 0.40,
    "cfi": "/6/14!/4/2/18/1:94",
    "text": { "before": "Quando chegou ao porto, ", "highlight": "olhou para o mar e pensou na viagem", "after": " que não fez." }
  },
  "end": {
    "type": "epub",
    "progression": 0.3721,
    "href": "OEBPS/capitulo-07.xhtml",
    "chapterProgression": 0.42,
    "cfi": "/6/14!/4/2/18/1:129"
  },
  "color": "yellow",
  "style": "highlight",
  "note": "Lembrar desta frase.",
  "createdAt": "2026-12-05T11:38:10.500Z",
  "updatedAt": "2026-12-05T11:39:02.001Z",
  "deleted": false,
  "deviceId": "dev_01H…",
  "receivedAt": "2026-12-05T11:41:10.004Z"
}
```

Destaque num PDF ou quadrinho:

```json
{
  "id": "0193a4f9-1d02-7f11-8a6b-55e0c1d2e3f4",
  "publicationId": "pub_7Kq…",
  "fileId": "file_A1…",
  "fileSha256": "9b1c…",
  "kind": "highlight",
  "locator": { "type": "page", "progression": 0.181, "page": 42, "pages": 232 },
  "rects": [
    { "x": 0.12, "y": 0.30, "w": 0.76, "h": 0.035 },
    { "x": 0.12, "y": 0.335, "w": 0.41, "h": 0.035 }
  ],
  "color": "blue",
  "createdAt": "2026-12-05T11:50:00.000Z",
  "updatedAt": "2026-12-05T11:50:00.000Z",
  "deleted": false,
  "deviceId": "dev_02J…",
  "receivedAt": "2026-12-05T11:50:01.311Z"
}
```

| Campo | Quem define | Obrigatório | Descrição |
|---|---|---|---|
| `id` | cliente | sim | UUID da anotação (seção 7.1). |
| `publicationId` | cliente | sim | Publicação anotada. Não pode mudar depois de criada. |
| `fileId` | cliente | sim, se não apagada | Arquivo em que o localizador vale. Numa publicação em partes, é a parte. |
| `fileSha256` | cliente | não | `sha256` do arquivo quando a anotação foi feita, para detectar troca de arquivo (seção 7.7). |
| `kind` | cliente | sim | `bookmark`, `highlight` ou `note`. |
| `locator` | cliente | sim, se não apagada | Localizador (seção 6.2) do ponto marcado ou do **início** do destaque. |
| `end` | cliente | ver tabela abaixo | Localizador `epub` do **fim** do destaque. |
| `rects` | cliente | ver tabela abaixo | Regiões destacadas na página `locator.page` (abaixo). |
| `color` | cliente | não | `yellow` (padrão), `green`, `blue`, `pink`, `purple` ou `orange`. O cliente mostra cores que não conhece como `yellow`. |
| `style` | cliente | não | `highlight` (fundo colorido, padrão), `underline` (sublinhado) ou `strikeout` (riscado). O cliente mostra estilos que não conhece como `highlight`. |
| `note` | cliente | ver tabela abaixo | Texto escrito pelo usuário, texto simples (sem HTML ou Markdown), até `limits.annotationNote` caracteres (seção 2). |
| `createdAt` | cliente | sim | Quando a anotação foi criada, no relógio do dispositivo. Não muda em edições. |
| `updatedAt` | cliente | sim | Quando a anotação foi criada, editada ou apagada pela última vez, no relógio do dispositivo. Usado para resolver conflitos. |
| `deleted` | cliente | não | `true` quando a anotação foi apagada. Padrão: `false`. |
| `deviceId` | servidor | — | Dispositivo que gravou a versão atual. |
| `receivedAt` | servidor | — | Quando o servidor gravou a versão atual. Usado pelo `since` (seção 4.2.1). |

Campos por tipo:

| `kind` | `locator` | `end` | `rects` | `locator.text.highlight` | `note` | `color`, `style` |
|---|---|---|---|---|---|---|
| `bookmark` | ponto marcado | não usa | não usa | não usa | opcional (rótulo do marcador) | não usa |
| `highlight` em EPUB | início do trecho | **obrigatório** | não usa | **obrigatório**: o texto selecionado | opcional | opcionais |
| `highlight` em formato `page` | a página | não usa | **obrigatório**, pelo menos um | opcional (PDF com camada de texto) | opcional | opcionais |
| `note` | ponto da nota | não usa | não usa | não usa | **obrigatório**, não vazio | não usa |

Regras dos localizadores em anotações:

- Em EPUB, `locator` e `end` **DEVEM** ter o mesmo `href`: um destaque não atravessa capítulos. O cliente que permitir seleções maiores divide-as em um destaque por capítulo.
- Em destaques de EPUB, o cliente **DEVE** enviar `locator.text.highlight` (até `limits.annotationText` caracteres) e **DEVERIA** enviar `locator.text.before` e `locator.text.after` com até 64 caracteres cada. É esse trecho que permite reencontrar o destaque quando o CFI não existe ou falha (seção 7.7). O `cfi` de `locator` e `end` é opcional.
- O localizador `page` ganha, só para anotações, o campo opcional `text` (mesmo formato do EPUB), com o texto selecionado num PDF que tem camada de texto.
- Em formato `page`, um destaque fica numa única página. Seleções que atravessam páginas viram um destaque por página.

Regiões (`rects`):

- Cada região é `{ "x", "y", "w", "h" }`, com números de 0 a 1 que são frações da largura e da altura da página.
- A origem (`x = 0`, `y = 0`) é o canto superior esquerdo da página **como é exibida**: em PDF, depois de aplicar a rotação da página (`/Rotate`) e usando a caixa de recorte (`CropBox`); em quadrinhos, a imagem inteira.
- `x + w` e `y + h` **NÃO DEVEM** passar de 1.

Uma anotação apagada (lápide) só precisa de `id`, `publicationId`, `kind`, `createdAt`, `updatedAt` e `deleted: true`. O servidor **PODE** descartar os demais campos de uma lápide.

### 7.3 Criar, editar e apagar

Todas as escritas usam o mesmo pedido, que é idempotente:

```
PUT /annotations/{id}
```

O corpo é o objeto da seção 7.2 sem os campos definidos pelo servidor (`deviceId`, `receivedAt`). O `id` do corpo, se presente, **DEVE** ser igual ao do caminho.

Apagar:

```json
{
  "publicationId": "pub_Lx2…",
  "kind": "highlight",
  "createdAt": "2026-12-05T11:38:10.500Z",
  "updatedAt": "2026-12-05T12:03:44.900Z",
  "deleted": true
}
```

Regras no servidor, nesta ordem:

1. Validar o corpo. `id` que não é UUID, `kind` desconhecido, campo obrigatório ausente (tabela de campos por tipo), `fileId` que não é da publicação, `rects` fora de 0..1, `locator` e `end` com `href` diferentes ou texto acima dos limites geram `400`. `publicationId` diferente do já gravado para esse `id` também gera `400`.
2. Publicação que não existe gera `404`, a não ser que a anotação já exista no servidor (seção 7.1).
3. Se `updatedAt` estiver mais de 5 minutos no futuro em relação ao relógio do servidor, o servidor **DEVE** substituí-lo pelo horário atual antes de comparar, como na seção 6.4.
4. Se não existir anotação com esse `id`, o servidor grava e responde `201 Created` com a anotação gravada.
5. Se existir e o `updatedAt` recebido for **mais novo** que o gravado, o servidor substitui a anotação inteira e responde `200 OK` com a anotação gravada. Isso vale também para lápides: uma escrita mais nova "desfaz" a exclusão.
6. Se o `updatedAt` recebido for **igual** ao gravado e o conteúdo for o mesmo (ignorando `deviceId` e `receivedAt`), o servidor não grava nada e responde `200 OK` com a anotação gravada. É o caso de um reenvio depois de falha de rede.
7. Nos demais casos (`updatedAt` mais antigo, ou igual com conteúdo diferente), o servidor não grava e responde `409 Conflict`, com `type` `…/stale-annotation` e a anotação atual em `current` (seção 10). O cliente **DEVE** substituir a sua cópia local por `current`.

Toda gravação (passos 4 e 5) gera o evento `annotation.updated` no WebSocket (seção 8.4).

Quando enviar: o cliente **DEVERIA** enviar cada criação, edição ou exclusão logo que acontece, e guardá-la para reenvio se estiver offline.

### 7.4 Ler uma anotação

```
GET /annotations/{id}
```

Devolve a anotação, inclusive se for uma lápide. `404` se o `id` nunca existiu na conta.

### 7.5 Listar anotações

```
GET /annotations?publicationId=pub_Lx2…
GET /annotations?since=2026-12-05T11:00:00.000Z
```

| Parâmetro | Descrição |
|---|---|
| `publicationId` | Só as anotações dessa publicação. |
| `since` | Lista incremental (seção 4.2.1), comparada com `receivedAt`. Com `since`, a lista **inclui lápides**; sem `since`, só anotações não apagadas. |

Resposta, paginada como na seção 4.2:

```json
{
  "annotations": [ { "id": "0193a4f2-…", "kind": "highlight", "…": "…" } ],
  "until": "2026-12-05T12:00:00.000Z",
  "page": { "size": 50, "next": null }
}
```

Ordem:

- Com `publicationId` e sem `since`: ordem de leitura, isto é, `locator.progression` crescente, depois `createdAt` e `id`. É a lista para a tela "Anotações" de um livro.
- Nos demais casos: `receivedAt` crescente, depois `id` (seção 4.2.1). `until` só vem nesses casos.

Sem nenhum parâmetro, a resposta traz todas as anotações não apagadas do usuário, em ordem de `receivedAt`, com `until`. É a sincronização completa de um dispositivo novo.

### 7.6 Uso offline e sincronização

1. O cliente grava localmente cada anotação criada, editada ou apagada, com o seu `updatedAt`, e a marca como pendente.
2. Ao reconectar, envia um `PUT` por anotação pendente. Só a versão mais recente de cada uma precisa ser enviada. Respostas `200`, `201` e `409` tiram a marca de pendente (no `409`, a cópia local vira `current`).
3. Em seguida, chama `GET /annotations?since=…` com o `until` da última sincronização bem-sucedida. Para cada anotação recebida, fica a que tiver `updatedAt` mais novo entre a local e a recebida; lápides apagam a cópia local.

Como a regra é "o mais recente vence", a ordem dos envios não altera o resultado final.

### 7.7 Reencontrar a anotação no arquivo

Os casos da seção 6.7 valem também para anotações, com estes detalhes:

| Situação | O que o cliente faz |
|---|---|
| Mesmo arquivo (`fileId` e `fileSha256` iguais) | Usa o localizador exato: `cfi` de `locator` e `end` em EPUB, `page` e `rects` em formato `page`. |
| EPUB substituído, ou CFI que falha | Procura `text.highlight` (com `before` e `after` para desempatar) no documento `href`; se não achar, no livro inteiro. Se não achar, mostra a anotação só na lista, na posição aproximada dada por `progression`. |
| PDF ou quadrinho substituído | Se `page` ainda existe, desenha `rects` nessa página e marca a anotação como "posição aproximada". Se houver `text`, o cliente **PODE** procurá-lo na página para corrigir as regiões. |
| Outro formato da mesma publicação | Mostra a anotação só na lista, com navegação aproximada por `progression`. Não desenha o destaque. |
| Arquivo ou publicação removidos | Mantém a anotação e a mostra na lista, sem navegação. |

O cliente **NÃO DEVE** reescrever o localizador de uma anotação só por ter aberto outro arquivo. Ele só envia um localizador novo se o usuário editar a anotação.


---

## 8. Eventos em tempo real (WebSocket)

*Era a seção 6.8 na 0.1. Na 0.2 ganhou tópicos, eventos de anotações e eventos de catálogo.* Disponível quando `features` contém `events`. Permite que um dispositivo saiba, na hora, que a posição ou uma anotação mudou em outro dispositivo, ou que o catálogo ganhou algo novo, sem precisar consultar o servidor.

### 8.1 Conexão

```
GET /events
Upgrade: websocket
```

O endereço é `api` com o esquema trocado para `wss://` (ou `ws://` em rede local sem TLS), ex.: `wss://livros.minhacasa.net/api/v0/events`. Todas as mensagens são objetos JSON em quadros de texto.

### 8.2 Autenticação

Como navegadores não permitem enviar o cabeçalho `Authorization` numa conexão WebSocket, o token vai na primeira mensagem:

```json
{ "type": "auth", "token": "pdsl_8f3a…", "topics": ["progress", "annotations", "catalog"] }
```

- `topics` é opcional (seção 8.3). *Novo na 0.2.*
- O servidor **DEVE** fechar a conexão com o código `4401` se o token for inválido ou se a mensagem `auth` não chegar em até 10 segundos.
- Se o token for revogado durante a conexão, o servidor **DEVE** fechá-la com `4401`.
- Clientes que conseguem enviar cabeçalhos **PODEM** usar `Authorization: Bearer …` no próprio pedido de upgrade; nesse caso a mensagem `auth` é dispensada, e os tópicos são escolhidos com `subscribe` (seção 8.3).

Após autenticar, o servidor responde:

```json
{ "type": "ready", "deviceId": "dev_01H…", "serverTime": "2026-12-05T12:20:00.000Z", "topics": ["progress", "annotations", "catalog"] }
```

`serverTime` permite ao cliente estimar a diferença entre o seu relógio e o do servidor. `topics` lista os tópicos ativos nesta conexão (*novo na 0.2*).

### 8.3 Tópicos

*Novo na 0.2.* Cada evento pertence a um tópico, e cada conexão recebe só os tópicos ativos:

| Tópico | Eventos | Exige em `features` |
|---|---|---|
| `progress` | `progress.updated`, `progress.deleted` | `progress` |
| `annotations` | `annotation.updated` | `annotations` |
| `catalog` | `publication.added`, `publication.updated`, `publication.removed` | `catalog-events` |

- Se o cliente não escolher tópicos, ficam ativos `progress` e `annotations` (os que o servidor suportar). `catalog` só é ativado a pedido, porque uma importação grande pode gerar muitos eventos. Assim, um cliente 0.1 continua recebendo os mesmos eventos de antes, mais `annotation.updated`, que ele ignora.
- O cliente escolhe os tópicos no campo `topics` de `auth` ou, a qualquer momento depois de `ready`, com:

```json
{ "type": "subscribe", "topics": ["progress", "catalog"] }
```

- `subscribe` **substitui** a lista inteira de tópicos ativos. O servidor responde com uma nova mensagem `ready` (mesmo `deviceId`, `serverTime` atualizado e `topics` efetivos).
- Tópicos que o servidor não conhece ou não suporta são ignorados e não aparecem em `topics` da resposta.

### 8.4 Mensagens do servidor

| `type` | Tópico | Quando | Conteúdo |
|---|---|---|---|
| `ready` | — | Logo após autenticar, e após cada `subscribe`. | `deviceId`, `serverTime`, `topics`. |
| `progress.updated` | `progress` | Um progresso do usuário foi gravado (seção 6.4). | `progress`: objeto de progresso completo (seção 6.3). |
| `progress.deleted` | `progress` | Um progresso do usuário foi apagado. | `publicationId`, `deviceId`, `deletedAt` (*`deletedAt` é novo na 0.2*). |
| `annotation.updated` | `annotations` | Uma anotação do usuário foi gravada, inclusive como lápide (seção 7.3). | `annotation`: objeto de anotação completo (seção 7.2). |
| `publication.added` | `catalog` | Publicação incluída no catálogo. | Os campos do objeto de mudança (seção 4.11): `id`, `at`, `publication`. |
| `publication.updated` | `catalog` | Publicação alterada, inclusive com capítulos novos. | `id`, `at`, `publication`, `fields`, `newParts` (seção 4.11). |
| `publication.removed` | `catalog` | Publicação removida. | `id`, `at`, `publicationId` (seção 4.11). |

Exemplos:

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

```json
{
  "type": "publication.updated",
  "id": "chg_000813",
  "at": "2026-12-05T12:30:02.118Z",
  "publication": { "id": "pub_7Kq…", "title": "Berserk", "…": "…" },
  "fields": ["files"],
  "newParts": [
    { "fileId": "file_C4…", "mediaType": "application/pdf", "part": { "index": 4, "number": 4, "title": "…" } }
  ]
}
```

Os eventos de catálogo enviados pelo WebSocket são os mesmos registrados em `GET /catalog/changes`, com o mesmo `id`. O cliente usa o `id` para não tratar duas vezes a mesma mudança.

### 8.5 Regras de entrega

- Eventos dos tópicos `progress` e `annotations` vão a todas as conexões do **mesmo usuário** com o tópico ativo, **exceto** às do dispositivo que causou a mudança.
- O servidor **NÃO DEVE** enviar eventos de progresso ou de anotações de outros usuários.
- Eventos do tópico `catalog` vão a todas as conexões, de qualquer usuário, com o tópico ativo.
- Um `PUT` recusado com `409`, ou um reenvio idempotente que não grava nada (seção 7.3, passo 6), não gera evento, porque nada mudou.
- O cliente **DEVE** ignorar tipos de mensagem que não conhece.

### 8.6 O que o cliente faz ao receber um evento

**`progress.updated`**

- Se a publicação não está aberta: atualiza a posição local.
- Se a publicação está aberta neste dispositivo: aplica a regra do `readAt` (seção 6.4). Se a posição recebida for mais recente, o cliente **DEVERIA** perguntar ao usuário antes de mover a página ("Você leu até a página 44 em outro dispositivo. Ir para lá?"), em vez de pular sem aviso.

**`annotation.updated`**

- Aplica a regra do `updatedAt` (seção 7.6, passo 3) contra a cópia local. Se a publicação está aberta, mostra, altera ou remove o destaque na tela sem mover a página.

**Eventos de catálogo**

- Atualizam caches locais (listas, capas, partes de uma publicação aberta) e podem gerar notificações (seção 8.7).

### 8.7 Notificações nos apps

*Novo na 0.2.* O PDSL não tem *push* pelo servidor. Os apps descobrem novidades do catálogo assim:

- **App aberto:** conexão WebSocket com o tópico `catalog` ativo.
- **App em segundo plano ou fechado:** tarefa periódica do sistema (no Android, `WorkManager`; no iOS, *background app refresh*) que chama `GET /catalog/changes?since=…` (seção 4.11). Intervalo sugerido: 1 hora, configurável pelo usuário, respeitando o mínimo do sistema (15 minutos no Android). O cliente **NÃO DEVERIA** manter o WebSocket aberto em segundo plano só para receber notificações.
- Na primeira execução (ou depois de um `410`), o cliente chama `GET /catalog/changes` **sem** `since` para obter o ponto de partida, e não notifica nada do que já existia.
- O cliente guarda o `until` da última consulta e os `id` das mudanças já tratadas pelo WebSocket, para não notificar duas vezes.

O que notificar (padrões recomendados; o usuário **DEVERIA** poder mudar cada um):

| Situação | Padrão | Exemplo de texto |
|---|---|---|
| `newParts` numa publicação que o usuário já começou a ler (tem progresso) | ligado | "Berserk: capítulo 4 disponível" |
| `publication.added` com `series` de uma série em que o usuário leu algum volume | ligado | "Novo volume de Berserk: volume 42" |
| Outras publicações incluídas | desligado | "5 novos livros na Biblioteca da Letícia" |

- Várias mudanças da mesma publicação ou série numa mesma consulta **DEVERIAM** virar uma única notificação ("Berserk: capítulos 4 a 7 disponíveis").
- Tocar na notificação **DEVERIA** abrir a publicação na primeira parte nova, ou o novo volume.
- `publication.updated` só com `metadata` ou `cover`, e `publication.removed`, não geram notificação.
- Para saber se o usuário "já começou a ler" ou "leu algum volume da série", o cliente usa os progressos sincronizados (seção 6.5); progressos apagados não contam.

### 8.8 Conexão e reconexão

- O servidor **DEVERIA** enviar *ping* (quadro de controle do WebSocket) a cada 30 segundos; o cliente responde com *pong*, como define a [RFC 6455](https://www.rfc-editor.org/rfc/rfc6455).
- Se a conexão cair, o cliente **DEVERIA** reconectar com espera exponencial (1 s, 2 s, 4 s… até 60 s).
- Eventos ocorridos enquanto o cliente estava desconectado **não** são reenviados. Após reconectar e receber `ready`, o cliente **DEVE** recuperar o que perdeu em cada tópico ativo: `GET /progress?since=…` (seção 6.5), `GET /annotations?since=…` (seção 7.5) e `GET /catalog/changes?since=…` (seção 4.11).
- O cliente **PODE** manter a conexão fechada quando estiver em segundo plano, para poupar bateria, e reconectar ao voltar.

### 8.9 Envio de dados

O canal WebSocket é só de notificação. O cliente continua gravando progresso por `PUT /progress/{publicationId}` (seção 6.4) e anotações por `PUT /annotations/{id}` (seção 7.3). As únicas mensagens que o cliente envia pelo WebSocket são `auth` e `subscribe`; o servidor ignora outras.

---

## 9. Versionamento

- A versão do protocolo aparece em `/.well-known/pdsl` (`pdsl`) e no caminho da API (`/api/v0`).
- Mudanças compatíveis (novos campos, novos endpoints opcionais) não mudam o caminho.
- Mudanças incompatíveis exigem novo caminho (`/api/v1`). O servidor **PODE** manter versões antigas em paralelo.
- Enquanto a versão for `0.x`, mudanças incompatíveis podem acontecer sem aviso. Por isso a 0.2 continua em `/api/v0`, mesmo com as mudanças incompatíveis listadas na seção 15.2; o cliente sabe qual versão o servidor fala pelo campo `pdsl` (seção 2.1).

---

## 10. Erros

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
| `400` | JSON inválido, campo obrigatório ausente, valor fora do permitido, `size` inválido, `sort` desconhecido ou cursor inválido. |
| `401` | Token ausente, inválido ou revogado. |
| `403` | Conta sem permissão (ex.: registro fechado). |
| `404` | Publicação, série, arquivo, progresso ou anotação inexistente, ou endpoint de uma capacidade que o servidor não oferece. |
| `409` | Progresso ou anotação enviados são mais antigos que os gravados (seções 6.4 e 7.3). |
| `410` | `since` mais antigo que o histórico guardado pelo servidor (seção 4.2.1). *Novo na 0.2.* |
| `416` | `Range` inválido no download. |
| `429` | Limite de requisições excedido; o servidor **DEVERIA** enviar `Retry-After`. |

Valores de `type` definidos pelo protocolo (todos com o prefixo `https://pdsl.dev/errors/`):

| `type` | Status | Campos extras |
|---|---|---|
| `stale-progress` | `409` | `current`: progresso gravado (seção 6.3). |
| `stale-annotation` | `409` | `current`: anotação gravada, possivelmente uma lápide (seção 7.2). *Novo na 0.2.* |
| `invalid-cursor` | `400` | — *Novo na 0.2.* |
| `since-too-old` | `410` | — *Novo na 0.2.* |

Outros erros **PODEM** usar `type` próprios da implementação ou `about:blank`. O cliente decide pelo `status` quando não conhece o `type`.

> **Suposição:** o domínio `pdsl.dev` nos `type` é apenas ilustrativo.

---

## 11. Segurança

- Senhas **DEVEM** ser guardadas com hash lento e salt (ex.: Argon2id ou bcrypt).
- Tokens **DEVEM** ter pelo menos 128 bits de aleatoriedade e ser guardados no servidor como hash.
- O servidor **DEVERIA** limitar tentativas de login por conta e por IP.
- O progresso e as anotações de um usuário **NÃO DEVEM** ser visíveis para outros usuários do mesmo servidor, nem pela API, nem pelo WebSocket. Um `id` de anotação que existe em outra conta é tratado como inexistente.
- Notas de anotações são texto livre do usuário: o cliente **DEVE** exibi-las como texto simples, sem interpretar HTML.
- Todo o catálogo (feeds, busca, séries, metadados, capas, downloads e mudanças do catálogo) **DEVE** exigir autenticação. Não existe catálogo público no PDSL; apenas `/.well-known/pdsl`, `POST /accounts` e `POST /sessions` são acessíveis sem token.
- O catálogo é o mesmo para todas as contas do servidor, por isso os eventos de catálogo podem ir a qualquer usuário autenticado.

---

## 12. Suposições feitas neste rascunho

Decisões que não foram discutidas e que eu tomei para o texto andar. Todas podem mudar.

1. **HTTP + JSON**, com documento de descoberta em `/.well-known/pdsl`.
2. **Login por usuário e senha**, gerando um token por dispositivo (seção 3).
3. **Um progresso por publicação**, não por arquivo. Se o usuário lê o EPUB e o PDF do mesmo livro, os dois compartilham a posição (de forma aproximada, seção 6.7).
4. **"Mais recente" significa o momento da leitura no dispositivo (`readAt`)**, não o momento em que o servidor recebeu. Isso faz a leitura offline funcionar corretamente, com proteção contra relógios adiantados.
5. **Página em PDF é o índice físico**, não o número impresso.
6. **Ordem das páginas de CBZ/CBR por ordem natural do nome do arquivo**, ignorando `ComicInfo.xml`.
7. **Mangá se diferencia apenas pelo metadado `readingDirection`**, definido pelo administrador.
8. **Em páginas duplas, vale a página de menor número.**
9. **Uma publicação pertence a no máximo uma série** (seção 4.9). *0.2.*
10. **O `id` da anotação é um UUID gerado pelo cliente**, para permitir criar anotações offline (seção 7.1). *0.2.*
11. **"O mais recente vence" vale para a anotação inteira**, não campo a campo: editar a nota num aparelho e a cor em outro ao mesmo tempo mantém só a edição mais recente (seção 7.3). *0.2.*
12. **Apagar uma anotação é gravá-la com `deleted: true`**, e não um `DELETE`, para que a exclusão siga a mesma regra de conflito (seção 7.3). *0.2.*
13. **Um destaque fica dentro de um capítulo (EPUB) ou de uma página (PDF e quadrinhos)** (seção 7.2). *0.2.*
14. **Seis cores fixas e três estilos de destaque**, em vez de cor livre, para que todos os clientes consigam mostrar (seção 7.2). *0.2.*
15. **Sem *push* pelo servidor**: notificações vêm do WebSocket com o app aberto e de consulta periódica em segundo plano (seção 8.7). *0.2.*
16. **Mudanças do catálogo agrupadas em janelas de até 60 segundos** e histórico de pelo menos 180 dias (seções 4.2.1 e 4.11). *0.2.*
17. **A 0.2 continua em `/api/v0`** (seção 9). *0.2.*

---

## 13. Decisões confirmadas

1. **Catálogo só com login** (Leticia, 2026-12-05): não há catálogo público; todo acesso ao catálogo exige uma conta no servidor (seção 11).
2. **Upload fora do protocolo** (Leticia, 2026-12-05): o PDSL não define envio de arquivos pelo cliente. Adicionar, editar e remover publicações é responsabilidade da interface de administração de cada servidor (seção 4.8).
3. **Recuperação de senha fora do protocolo** (Leticia, 2026-12-05): cada servidor define como o usuário recupera ou troca a senha (seção 3.4).
4. **Notificações em tempo real via WebSocket** (Leticia, 2026-12-05): o servidor avisa os outros dispositivos do usuário quando a posição muda (seção 8).
5. **Webtoons usam o localizador `page`** (Leticia, 2026-12-05): `readingDirection: "ttb"` com `page` + `pageProgression` basta; não há localizador próprio para rolagem contínua (seção 6.2).
6. **Sem histórico de posições** (Leticia, 2026-12-05): o servidor guarda apenas a última posição de cada publicação (seção 6.1).
7. **"O mais recente vence" vale também para marcadores e anotações** (Leticia, 2026-12-05): aplicado na seção 7.
8. **Sem ponte para OPDS por enquanto** (Leticia, 2026-12-05): esta versão não expõe o catálogo como feed OPDS. O assunto pode voltar em versões futuras (seção 1.2).
9. **Mangá em arquivo único ou um arquivo por capítulo** (Leticia, 2026-12-05): o servidor deve suportar as duas formas (seção 4.5).
10. **Conteúdo da versão 0.2** (Leticia, 2026-12-05): marcadores e anotações (seção 7), séries com volumes ordenados (seção 4.9), identificadores externos (seção 4.10), busca com filtros e paginação (seções 4.2 e 4.3) e eventos de catálogo para novos livros e capítulos, com notificações nos apps mobile (seções 4.11 e 8).
11. **Exclusões de progresso no `GET /progress`** (2026-12-05): o campo `deleted`, que o servidor de referência já enviava, passa a fazer parte da spec (seção 6.5).

---

## 14. Questões em aberto

1. **Nome do domínio e registro dos tipos de erro** (`pdsl.dev` é provisório).
2. **Notificações *push*.** Um servidor self-hosted não tem como usar FCM sem configuração extra. UnifiedPush ou Web Push poderiam entrar numa versão futura, como capacidade opcional.
3. **Progresso apagado e dispositivo offline.** Hoje, um dispositivo que ficou offline e envia uma posição antiga depois de um `DELETE /progress` recria essa posição. Comparar `readAt` com `deletedAt` evitaria isso, mas mistura relógio do cliente com o do servidor.
4. **Mais de uma série por publicação** (ex.: uma subsérie dentro de uma saga maior).
5. **Itens propostos e ainda não escolhidos:** status de leitura, estatísticas, preferências sincronizadas, coleções do usuário, perfis e escopos de token, ponte com KOSync, exportação e importação de progresso e anotações.

---

## 15. Mudanças em relação à 0.1

### 15.1 Novidades

Todas são adicionais: um cliente 0.1 continua funcionando com um servidor 0.2, e vice-versa, porque os dois lados ignoram campos desconhecidos e consultam `features`.

| O quê | Seções |
|---|---|
| Capacidades `annotations`, `series` e `catalog-events`; campos `search` e `limits` na descoberta; regras de negociação. | 2, 2.1 |
| Paginação detalhada: limites de `size`, `page.total`, ordem estável, cursor inválido. | 4.2 |
| Listas incrementais com `since` e `until`, e resposta `410` quando o histórico já foi descartado. | 4.2.1 |
| Busca com filtros repetíveis (`author`, `series`, `seriesId`, `language`, `format`, `identifier`) e ordenação (`sort`). | 4.3 |
| `series.id` na publicação; séries como objetos, endpoints `/series`, ordem dos volumes e próximo volume. | 4.4, 4.9 |
| Registro de esquemas de identificadores externos e regras para reconhecer a mesma obra em outro servidor. | 4.10 |
| Histórico de mudanças do catálogo (`GET /catalog/changes`), com capítulos novos em `newParts`. | 4.11 |
| Campo `deleted` e `until` em `GET /progress`. | 6.5 |
| Marcadores, destaques e notas, com sincronização "o mais recente vence". | 7 |
| WebSocket: tópicos, `subscribe`, `annotation.updated`, eventos de catálogo e `deletedAt` em `progress.deleted`. | 8 |
| Orientações de notificações nos apps mobile. | 8.7 |
| Novos `type` de erro e status `410`. | 10 |

### 15.2 Mudanças incompatíveis

Mudanças que podem quebrar uma implementação que seguia a 0.1 ao pé da letra:

1. **Identificadores normalizados.** O servidor **DEVE** devolver `scheme` em minúsculas e `value` na forma normalizada da seção 4.10 (ex.: ISBN-13 sem hífens). Valores como `{"scheme": "ISBN", "value": "85-7351-789-X"}` deixam de ser válidos. *Servidor:* normalizar ao gravar e converter os dados já gravados. *Cliente:* nada a fazer, a menos que dependa do formato antigo.
2. **Formato de `GET /progress` fixado.** A 0.1 dizia apenas "paginada como os feeds". A 0.2 fixa `{ "progress": [...], "deleted": [...], "until": "...", "page": {...} }`. O servidor e os clientes de referência já usavam `progress`, `deleted` e `page`.
3. **`since` usa o relógio do servidor.** O cliente **NÃO DEVE** mais montar `since` com o próprio relógio; deve usar o `until` devolvido pela última sincronização (seção 4.2.1). Um cliente 0.1 que use o relógio local pode perder ou repetir mudanças quando os relógios divergem.
4. **Novo status `410 Gone`** em `GET /progress?since=…` quando o histórico de exclusões já foi descartado. O cliente precisa tratá-lo fazendo a sincronização completa.
5. **Semântica da busca.** `language` passa a casar por prefixo de subetiquetas (`pt` encontra `pt-BR`); `author` e `series` passam a exigir nome exato, sem diferenciar maiúsculas; a ordenação padrão fica definida (`relevance` com `q`, `title` sem `q`); `sort` desconhecido gera `400`. Os resultados de uma mesma busca podem mudar.
6. **Erros de paginação.** `size` não inteiro ou menor que 1 e cursor inválido passam a gerar `400` (a 0.1 não definia).

### 15.3 Esclarecimentos

Pontos que a 0.1 deixava em aberto e que a 0.2 fixa conforme o que as implementações de referência já faziam:

- Todo `href` é relativo a `api` (seção 1.4).
- O `href` do localizador `epub` e de `chapters[].href` é o caminho do documento a partir da raiz do ZIP, sem fragmento (seção 6.2).
- `DELETE /progress/{publicationId}` responde `204` (seção 6.5).
- `page.next` já traz os filtros do pedido original (seção 4.2).

### 15.4 Seções renumeradas

| 0.1 | 0.2 |
|---|---|
| 6.8 Notificações em tempo real (WebSocket) | 8 Eventos em tempo real (WebSocket) |
| 7 Versionamento | 9 |
| 8 Erros | 10 |
| 9 Segurança | 11 |
| 10 Suposições | 12 |
| 11 Decisões confirmadas | 13 |
| 12 Questões em aberto | 14 |

As seções 1 a 6.7 mantêm a numeração. As seções 4.2.1, 4.9, 4.10, 4.11, 7 e 15 são novas.

### 15.5 O que muda em cada implementação de referência

Resumo para as atualizações que virão depois desta spec:

- **Servidor (`server/`):** campos novos da descoberta; paginação por chave e erros de `size` e cursor; `until` e `410` nas listas incrementais; filtros repetíveis, `seriesId`, `identifier` e `sort` na busca; tabela e endpoints de séries, com capa; normalização e validação de identificadores no admin (e migração dos já gravados); registro de mudanças do catálogo com agrupamento; tabela e endpoints de anotações com lápides; tópicos, `subscribe` e eventos novos no WebSocket.
- **App Android (`android/`):** marcadores, destaques e notas em EPUB (Readium) e PDF/CBZ/CBR (regiões), com sincronização offline; tela de série e "próximo volume"; filtros e ordenação na busca; uso de `until`; tópico `catalog` no WebSocket e tarefa periódica com `WorkManager` para notificações (seção 8.7).
- **Plugin KOReader (`kindle/`):** sincronizar marcadores e destaques do KOReader (convertendo a seleção em `href` + `text`, seção 7.2); uso de `until`; tratamento de `410`. Notificações de catálogo são opcionais em e-readers, que normalmente não ficam conectados em segundo plano.
