# Cliente PDSL para Kindle (plugin do KOReader)

Plugin do [KOReader](https://koreader.rocks) que conecta o leitor a um servidor PDSL: navega no catálogo, baixa EPUB, PDF, CBZ e CBR, sincroniza a posição de leitura, os marcadores e os destaques com os outros aparelhos, organiza séries e avisa de livros novos. Implementa a versão 0.2 da SPEC.

## Por que um plugin do KOReader

Os Kindles e-ink não têm SDK público de apps. As alternativas eram:

| Caminho | Catálogo | Leitura de EPUB/PDF/CBZ | Sincronizar posição | Precisa de jailbreak |
|---|---|---|---|---|
| **Plugin do KOReader** (este) | sim | sim, com o leitor do KOReader | sim | sim |
| Página web no navegador do Kindle | sim | não: o navegador não entrega EPUB/PDF à biblioteca e não sabe onde você parou | não | não |
| Extensão KUAL sozinha | só um lançador | não | não | sim |

Os **Kindle Fire** rodam Fire OS (Android): neles use o app de `android/`.

O mesmo plugin funciona em qualquer aparelho com KOReader: Kobo, PocketBook, reMarkable, Android e Linux.

## Instalar no Kindle

1. **Desbloquear o Kindle (jailbreak).** Siga o guia do [Kindle Modding](https://kindlemodding.org/jailbreaking/). No fim de 2026 os métodos atuais são o *Vera* e o *SpiderCat*, para firmware até 5.19.x. Veja o seu em *Configurações → Opções do dispositivo → Informações do dispositivo*. Antes, desligue o Wi-Fi para o Kindle não se atualizar sozinho.
2. **Instalar o KUAL e o KOReader.** O mesmo guia mostra como ([instalar o KOReader](https://kindlemodding.org/jailbreaking/post-jailbreak/koreader)). Baixe o KOReader na [página de versões](https://github.com/koreader/koreader/releases): `koreader-kindlehf-*.zip` para firmware 5.16.3 ou mais novo, `koreader-kindlepw2-*.zip` para Paperwhite 2 em diante com firmware até 5.16.2. As pastas `extensions` e `koreader` vão na raiz do Kindle, não em `documents`.
3. **Copiar o plugin.** Ligue o Kindle no computador por USB e copie a pasta `pdsl.koplugin` deste diretório para `koreader/plugins/` na raiz do Kindle. O resultado é `koreader/plugins/pdsl.koplugin/main.lua`.
4. Ejete o Kindle e abra o KOReader pelo KUAL. Se ele já estava aberto, reinicie o KOReader para carregar o plugin.

Em outros aparelhos, a pasta `plugins/` fica dentro da pasta de dados do KOReader. No Android é `koreader/plugins/` no armazenamento interno.

## Usar

No gerenciador de arquivos do KOReader, abra o menu da **lupa** → **Biblioteca PDSL**.

- **Conectar a um servidor PDSL:** endereço (ex.: `192.168.0.10:8080`), usuário e senha. O Kindle aparece na lista de dispositivos do admin como `KOReader (modelo)`.
- **Abrir catálogo:** *Continuar lendo*, *Adicionados recentemente*, *Séries*, as coleções e listas do servidor, e busca (ícone da lupa no canto). Cada publicação mostra os formatos, a série e o volume, os identificadores (ISBN e outros, em *Descrição*) e, em mangás por capítulo, as partes. Livros já baixados aparecem com ✓.
- **Busca:** texto livre e, conforme o que o servidor oferece, autor, idioma, identificador (ex.: `isbn:9788573517897`), formato (EPUB, PDF, quadrinhos) e ordem (relevância, título, adicionados, publicação, série). Os resultados chegam em páginas; *Carregar mais…* busca a próxima.
- **Séries:** a tela da série mostra os volumes em ordem, a situação e a descrição. Na publicação, *Ver a série* leva até ela.
- Os livros vão para `PDSL/` dentro da pasta inicial do KOReader (no Kindle, `/mnt/us/documents/PDSL`). Dá para trocar em *Pasta de download*.
- **Download automático:** ao conectar no Wi-Fi, o plugin baixa os livros do servidor que ainda não estão no aparelho, um por vez, com um aviso no rodapé. Por padrão traz **toda a biblioteca**; em *Baixar ao conectar no Wi-Fi* dá para escolher *Só livros novos e partes novas* (os adicionados depois de escolher a opção, mais partes novas do que já foi baixado) ou *Desligado*, e também *Baixar agora* e *Parar downloads em andamento*.
  - Só baixa fora da leitura: o download do KOReader trava a tela enquanto dura. Se você abrir um livro, ele para e continua na próxima conexão ou ao voltar para a biblioteca.
  - De cada publicação vem um formato só: o que você já tiver baixado; senão EPUB, depois CBZ, PDF e CBR. Em mangás por capítulo, todas as partes.
  - Um livro que você apagar do aparelho não é baixado de novo sozinho (o catálogo e *Baixar* continuam funcionando).
  - Para quando restariam menos de 300 MB livres.
  - Publicações com o mesmo título ganham nomes diferentes (`Título (2).cbz`).

Depois disso é só ler normalmente:

- **Ao abrir** um livro baixado do servidor, o plugin busca a posição salva. Se outro aparelho leu depois, o livro pula para lá e mostra "Posição sincronizada".
- **Durante a leitura** a posição sobe no máximo a cada 30 segundos, e também ao fechar o livro e ao pôr o Kindle para dormir.
- **Marcadores, destaques e notas** feitos no KOReader sobem ao servidor alguns segundos depois de criados, editados ou apagados, e ao fechar o livro. Ao abrir, os de outros aparelhos aparecem no livro, e os apagados em outro aparelho somem daqui.
- **Sem Wi-Fi**, posição e anotações ficam guardadas e são enviadas quando a rede voltar. Dá para forçar em *Enviar pendentes*.
- Dentro do livro, **Biblioteca PDSL → Sincronizar posição e anotações agora** envia e busca na hora. Também dá para ligar a um gesto (*Sincronizar posição*).
- Em publicações divididas em partes, ao chegar ao fim de uma parte o plugin oferece abrir ou baixar a próxima. No fim de um volume de série, oferece o próximo volume.
- **Novidades:** com o Wi-Fi ligado, o plugin pergunta ao servidor o que mudou no catálogo (ao conectar, ao abrir o catálogo e de hora em hora). Avisa de partes novas de publicações que você está lendo e de volumes novos de séries que você leu, agrupados. Os avisos ficam em *Novidades*; em *Avisos de novidades* dá para ligar ou desligar cada tipo, incluindo outros livros novos (desligado por padrão).

Se o livro for movido de pasta pelo KOReader, o vínculo com o servidor continua, porque ele também fica guardado no `.sdr` do livro.

### Na biblioteca do KOReader e no SimpleUI

Ao baixar, o plugin grava no livro o título, os autores, a série e o número do volume, o idioma, os assuntos (como etiquetas) e a descrição que estão no servidor, e usa a capa do servidor como capa do livro. Fica no `custom_metadata.lua` e no `cover.jpg` do `.sdr`, os mesmos arquivos de *Informações do livro → editar*. Assim o livro aparece com esses dados no mosaico e na lista do KOReader e em plugins que leem o cache de livros, como o [SimpleUI](https://github.com/doctorhetfield-cmd/simpleui.koplugin): os livros de `PDSL/` entram nas abas Biblioteca, Autores, Séries e Etiquetas dele, sem mudar nada no SimpleUI. Partes de um mangá sem série aparecem como volumes de uma série com o nome da publicação.

- Um campo que você editou no KOReader não é sobrescrito, nem uma capa que você escolheu.
- Quando a publicação muda no servidor, os dados são atualizados ao abrir o livro.
- Livros baixados antes desta versão ganham os dados na primeira vez que o plugin carrega. As capas deles, e qualquer atualização geral, vêm em *Biblioteca PDSL → Atualizar dados e capas na biblioteca*.
- Livros do servidor que ainda não foram baixados não aparecem na Biblioteca do SimpleUI, só no catálogo do plugin.
- O KOReader só aplica os dados ao ler as informações do livro. Com o plugin *CoverBrowser* (Capas) desligado, a lista mostra o nome do arquivo.

## Como a posição é traduzida

| Formato | O KOReader usa | O PDSL recebe |
|---|---|---|
| PDF, CBZ, CBR | número da página | localizador `page` (`page`, `pages`, `progression`) |
| EPUB | *xpointer* do crengine, ex.: `/body/DocFragment[7]/body/p[3]/text().42` | localizador `epub`: `href` do capítulo e `chapterProgression` |

No EPUB, `DocFragment[n]` é o n-ésimo item do *spine* do OPF. O plugin lê o OPF de dentro do próprio arquivo para achar o `href` (caminho a partir da raiz do ZIP, igual ao app Android e ao servidor). A fração do capítulo é medida pela altura renderizada. Ao restaurar, o caminho é o inverso. Quando o `href` não existe no arquivo, o plugin usa `progression`, como manda a SPEC 6.7.

Quando a posição salva é de outro formato, ou de outra parte de um mangá, vale a tabela da SPEC 6.7: localizador exato no mesmo arquivo, oferta para abrir a outra parte, ou só a fração global.

## Como as anotações são traduzidas

| KOReader | PDSL |
|---|---|
| marcador (sem estilo) | `kind: bookmark`; com nota, `kind: note` |
| destaque (`lighten`, `invert`) | `kind: highlight`, `style: highlight` |
| sublinhado (`underscore`) | `style: underline` |
| tachado (`strikeout`) | `style: strikeout` |
| cores `red`, `orange`, `yellow`, `green`, `blue`, `purple` | iguais; `olive` vira `green`, `cyan` vira `blue`, `gray` vira `yellow`; `pink` volta como `red` |

No EPUB o início e o fim do destaque vão como localizador `epub` (mesmo `href`, SPEC 7.4) com o texto destacado e um pouco de contexto em `text`. Um destaque vindo de outro aparelho é posicionado procurando esse texto no capítulo, perto da fração indicada. Em PDF, CBZ e CBR vão os retângulos (`rects`) em frações da página.

Destaques de outros arquivos da mesma publicação (outro formato ou outra parte) não são desenhados no livro aberto; ficam em *Anotações de outros arquivos*.

## Limitações conhecidas

- **Jailbreak obrigatório no Kindle.** Sem ele não há como rodar código de terceiros no Kindle e-ink.
- **Ordem das páginas de CBZ/CBR.** O KOReader ordena as imagens pelo MuPDF, não pela regra da SPEC 5.1. Na maioria dos arquivos as duas dão o mesmo resultado. Se o total de páginas não bater com o do servidor, o plugin usa só a fração (`progression`) para não pular para a página errada.
- **CFI e trecho de texto** (`cfi`, `text`) não são enviados nem lidos. A SPEC trata os dois como opcionais, e o app Android também usa `href` + `chapterProgression`.
- **Sem WebSocket.** O KOReader não tem cliente WebSocket e no e-ink o Wi-Fi vive desligado para poupar bateria. Por isso posição e anotações são buscadas ao abrir o livro e ao acordar o aparelho, e as novidades do catálogo por consulta a `/catalog/changes` (SPEC 8.7, aparelhos sem conexão contínua). Os avisos aparecem dentro do KOReader, não na tela de bloqueio do Kindle.
- **Destaque que cruza capítulos** é cortado no fim do capítulo onde começa, porque a SPEC pede o mesmo `href` no início e no fim.
- Se o texto de um destaque vindo de outro aparelho não for achado no capítulo (arquivo diferente, por exemplo), ele não é desenhado e aparece em *Anotações de outros arquivos*.
- A conexão é testada pelo KOReader resolvendo um nome na internet. Um servidor só de rede local funciona, mas a rede precisa ter acesso à internet para o KOReader considerar que está online.

## Desenvolvimento

```
pdsl.koplugin/
  _meta.lua        nome e descrição do plugin
  main.lua         menu, login, ganchos do leitor e sincronização
  pdslbrowser.lua  telas do catálogo e da publicação
  pdslapi.lua      cliente HTTP do PDSL
  pdslannotations.lua  sincronização de marcadores e destaques
  pdslnews.lua     novidades do catálogo e avisos
  pdslcore.lua     regras puras: datas, localizadores, partes, OPF, busca, séries, cores, avisos
tests/
  core_test.lua         testes de pdslcore (sem rede)
  api_test.lua          pdslapi contra o servidor de referência
  kostubs.lua           imitações dos módulos do KOReader para rodar o plugin fora dele
  plugin_test.lua       o plugin inteiro (login, abrir livro, anotações, novidades) contra o servidor
  run_integration.sh    sobe o servidor, importa exemplos e roda api_test.lua e plugin_test.lua
  e2e_koreader.sh       roda o plugin dentro do KOReader para Linux, sem tela
```

Testes (da raiz do repositório; precisam de `luajit`, `lua-socket` e `lua-json`):

```sh
luajit kindle/tests/core_test.lua
(cd server && ./gradlew installDist) && kindle/tests/run_integration.sh
```

Teste de ponta a ponta no KOReader de verdade. Baixe `koreader-linux-x86_64-*.tar.xz` da página de versões, extraia, e rode com `xvfb-run` instalado:

```sh
KOREADER=/caminho/lib/koreader kindle/tests/e2e_koreader.sh /tmp/capturas
```

Um "outro aparelho" grava posições no servidor. O teste então faz login pelo plugin, baixa um EPUB e um PDF, confere que cada um abriu na posição certa, vira páginas e confere que a posição nova chegou ao servidor. Com uma pasta como argumento, salva capturas de tela.

Para depurar no aparelho, ligue os logs de depuração nas opções de desenvolvedor do KOReader (menu de ferramentas) e veja `koreader/crash.log`. As mensagens do plugin começam com `PDSL:`.
