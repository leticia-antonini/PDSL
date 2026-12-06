# Servidor de referência PDSL

Implementação em Kotlin (Ktor + SQLite) da [especificação PDSL 0.2](../SPEC.md). Serve o catálogo, distribui EPUB, PDF, CBZ e CBR, sincroniza a posição de leitura entre dispositivos e traz uma interface web de administração para gerenciar o acervo e as contas.

## Instalar com Docker Compose

Não precisa clonar o repositório. Numa pasta qualquer do servidor:

```sh
mkdir pdsl && cd pdsl
curl -LO https://github.com/leticia-antonini/PDSL/releases/latest/download/docker-compose.yml
docker compose up -d
```

O `docker-compose.yml` vem anexado a cada release e usa a imagem `ghcr.io/leticia-antonini/pdsl-server`, publicada para `linux/amd64` e `linux/arm64` (como um Raspberry Pi 4 ou 5).

| Tag | Conteúdo |
|---|---|
| `latest` | Última release estável (padrão). |
| `0.2.0`, `0.2`… | Uma versão específica, ou a última correção de uma versão. |

- **Atualizar:** `docker compose pull && docker compose up -d`. O banco de uma versão anterior é migrado sozinho na subida; faça backup de `data/` antes.
- **Fixar uma versão:** crie um arquivo `.env` ao lado do compose com `PDSL_VERSION=0.2`. As variáveis da tabela abaixo também podem ir nesse `.env`.
- **Compilar do código** (com o repositório clonado): `cd server && docker compose -f docker-compose.yml -f docker-compose.dev.yml up -d --build`.

Abra `http://localhost:8080/admin`. No primeiro acesso a tela pede para criar a conta de administrador (ela também entra no app de leitura). No app, informe o endereço `http://IP-DO-SERVIDOR:8080`.

Pastas criadas ao lado do `docker-compose.yml`:

| Pasta | Conteúdo |
|---|---|
| `data/` | Banco SQLite (`pdsl.db`), arquivos do acervo (`library/`) e capas (`covers/`). É o que precisa de backup. |
| `import/` | Coloque arquivos aqui para importar pela tela **Importar** do admin. Montada só para leitura. |

Variáveis de ambiente (todas opcionais):

| Variável | Padrão | Uso |
|---|---|---|
| `PDSL_PUBLIC_URL` | detectado pelo pedido | Endereço público, ex.: `https://livros.minhacasa.net`. Usado no campo `api` da descoberta. Sem `http://` ou `https://`, o servidor assume `https://`; valor sem nome de servidor impede a subida. |
| `PDSL_TRUST_PROXY` | `false` | `true` quando há um proxy reverso com HTTPS na frente (lê `X-Forwarded-*`). |
| `PDSL_SERVER_NAME` | `Biblioteca PDSL` | Nome inicial da instância (pode mudar no admin). |
| `PDSL_ADMIN_USERNAME` / `PDSL_ADMIN_PASSWORD` | — | Cria o administrador no primeiro início, sem a tela de configuração. |
| `PDSL_PORT` | `8080` | Porta HTTP. |
| `PDSL_DATA_DIR` / `PDSL_IMPORT_DIR` | `/data` / `/import` | Pastas de dados e de importação. |

Para expor na internet, coloque um proxy reverso com TLS (Caddy, Nginx, Traefik) na frente, defina `PDSL_PUBLIC_URL` e `PDSL_TRUST_PROXY=true`. A spec pede que o login não trafegue sem TLS fora da rede local.

## Rodar sem Docker

Requer JDK 21.

```sh
cd server
./gradlew run            # sobe em http://localhost:8080, dados em ./data
./gradlew test           # testes
./gradlew installDist    # gera build/install/pdsl-server/bin/pdsl-server
```

## Interface de administração (`/admin`)

- **Publicações:** enviar arquivos, editar metadados (título, autores, série, idioma, direção de leitura, layout, descrição, assuntos, identificadores), trocar a capa, adicionar formatos ou capítulos, editar a lista de capítulos de cada arquivo, apagar.
- **Importar:** lê a pasta de importação. Cada arquivo solto vira uma publicação; cada pasta vira uma publicação com um arquivo por capítulo (spec 4.5, forma B), na ordem natural dos nomes.
- **Coleções:** viram feeds na raiz do catálogo (`/catalog/collections/{slug}`).
- **Usuários:** criar contas, trocar senha, dar ou tirar admin, ver e desconectar dispositivos.
- **Convites** e **Configurações:** modo de registro (`open`, `invite`, `closed`) e nome do servidor.

Ao enviar um arquivo, o servidor lê o que der dos metadados internos (OPF do EPUB, info do PDF, `ComicInfo.xml` de quadrinhos), conta as páginas, extrai capítulos (navegação do EPUB, índice do PDF) e gera a capa a partir do arquivo. Um `ComicInfo.xml` com `Manga=YesAndRightToLeft` já marca a publicação como `rtl`.

## Decisões onde a spec deixa espaço

Estas escolhas valem para este servidor. As que afetam clientes foram combinadas com o app Android.

1. **`href` relativos à `api`.** Links de navegação, capas, arquivos e `page.next` são caminhos como `/catalog/recent`, a ser concatenados à URL `api`.
2. **Formato das listas.** `GET /sessions` devolve `{"sessions": [...]}`, com `deviceId`, `name`, `client`, `createdAt`, `lastSeenAt`, `expiresAt` e `current`. `GET /progress` devolve `{"progress": [...], "deleted": [...], "page": {...}}`.
3. **`since` usa o relógio do servidor** (`receivedAt`), não o `readAt` do cliente, para não perder posições gravadas com relógio atrasado.
4. **Exclusões no `since`.** A spec não diz como um dispositivo offline descobre um `DELETE /progress`. O servidor guarda a exclusão e a devolve em `deleted: [{publicationId, deviceId, deletedAt}]`. Clientes que não conhecem o campo o ignoram.
5. **`href` de EPUB** (localizador e `chapters[].href`) é o caminho a partir da raiz do ZIP, sem fragmento, ex.: `OEBPS/text/cap01.xhtml`.
6. **Conta:** o objeto de conta é `{id, username, createdAt}`. Usuário com 2 a 64 caracteres; senha com no mínimo 8.
7. **Erros fora da tabela da spec:** nome de usuário em uso responde `409` com `type` `.../username-taken`; registro fechado ou convite inválido, `403`.
8. **`progression` fora de 0..1, `page` < 1 ou `fileId` de outra publicação** respondem `400`.
9. **Feeds extras:** `/catalog/authors` e `/catalog/series` são feeds só de navegação que apontam para `/catalog/search?author=…` e `?series=…`.
10. **Bloqueio de login:** 10 falhas em 15 minutos por IP ou por usuário geram `429` com `Retry-After`.

## Limitações conhecidas

- **CBR:** só RAR4 (biblioteca junrar). Arquivos RAR5 são recusados no envio com uma mensagem pedindo conversão para CBZ.
- **AVIF:** páginas AVIF contam para o total de páginas, mas a capa não é gerada a partir delas.
- **Troca de senha pelo próprio usuário:** a spec deixa para o servidor; aqui só o administrador troca senhas.
- Os tokens não expiram (`expiresAt: null`); são revogados pelo app, pelo admin ou ao trocar a senha com "desconectar dispositivos".

## Estrutura do código

| Arquivo | Conteúdo |
|---|---|
| `Main.kt` | Configuração do Ktor e início do servidor. |
| `Api.kt` | Rotas do protocolo: descoberta, contas, sessões, catálogo, downloads, progresso, WebSocket. |
| `Admin.kt`, `AdminSupport.kt` | Interface web de administração. |
| `Accounts.kt` | Usuários, sessões de dispositivo, convites, configurações, limite de login. |
| `Library.kt` | Publicações, arquivos, coleções, capas e importação. |
| `Media.kt` | Leitura de EPUB, PDF, CBZ e CBR (páginas, capítulos, metadados, capa). |
| `Progress.kt`, `Events.kt` | Sincronização de posição e notificações em tempo real. |
| `Db.kt` | SQLite e esquema. |
