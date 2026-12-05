# Cliente PDSL para Kindle (plugin do KOReader)

Plugin do [KOReader](https://koreader.rocks) que conecta o leitor a um servidor PDSL: navega no catálogo, baixa EPUB, PDF, CBZ e CBR e sincroniza a posição de leitura com os outros aparelhos (SPEC seções 2 a 6).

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
- **Abrir catálogo:** *Continuar lendo*, *Adicionados recentemente*, as coleções e listas do servidor, e busca (ícone da lupa no canto). Cada publicação mostra os formatos e, em mangás por capítulo, as partes. Livros já baixados aparecem com ✓.
- Os livros vão para `PDSL/` dentro da pasta inicial do KOReader (no Kindle, `/mnt/us/documents/PDSL`). Dá para trocar em *Pasta de download*.

Depois disso é só ler normalmente:

- **Ao abrir** um livro baixado do servidor, o plugin busca a posição salva. Se outro aparelho leu depois, o livro pula para lá e mostra "Posição sincronizada".
- **Durante a leitura** a posição sobe no máximo a cada 30 segundos, e também ao fechar o livro e ao pôr o Kindle para dormir.
- **Sem Wi-Fi**, a posição fica guardada e é enviada quando a rede voltar. Dá para forçar em *Enviar posições pendentes*.
- Dentro do livro, **Biblioteca PDSL → Sincronizar posição agora** envia e busca na hora. Também dá para ligar a um gesto (*Sincronizar posição*).
- Em publicações divididas em partes, ao chegar ao fim de uma parte o plugin oferece abrir ou baixar a próxima.

Se o livro for movido de pasta pelo KOReader, o vínculo com o servidor continua, porque ele também fica guardado no `.sdr` do livro.

## Como a posição é traduzida

| Formato | O KOReader usa | O PDSL recebe |
|---|---|---|
| PDF, CBZ, CBR | número da página | localizador `page` (`page`, `pages`, `progression`) |
| EPUB | *xpointer* do crengine, ex.: `/body/DocFragment[7]/body/p[3]/text().42` | localizador `epub`: `href` do capítulo e `chapterProgression` |

No EPUB, `DocFragment[n]` é o n-ésimo item do *spine* do OPF. O plugin lê o OPF de dentro do próprio arquivo para achar o `href` (caminho a partir da raiz do ZIP, igual ao app Android e ao servidor). A fração do capítulo é medida pela altura renderizada. Ao restaurar, o caminho é o inverso. Quando o `href` não existe no arquivo, o plugin usa `progression`, como manda a SPEC 6.7.

Quando a posição salva é de outro formato, ou de outra parte de um mangá, vale a tabela da SPEC 6.7: localizador exato no mesmo arquivo, oferta para abrir a outra parte, ou só a fração global.

## Limitações conhecidas

- **Jailbreak obrigatório no Kindle.** Sem ele não há como rodar código de terceiros no Kindle e-ink.
- **Ordem das páginas de CBZ/CBR.** O KOReader ordena as imagens pelo MuPDF, não pela regra da SPEC 5.1. Na maioria dos arquivos as duas dão o mesmo resultado. Se o total de páginas não bater com o do servidor, o plugin usa só a fração (`progression`) para não pular para a página errada.
- **CFI e trecho de texto** (`cfi`, `text`) não são enviados nem lidos. A SPEC trata os dois como opcionais, e o app Android também usa `href` + `chapterProgression`.
- **Notificações em tempo real** (WebSocket, SPEC 6.8) não são usadas. No e-ink o Wi-Fi vive desligado para poupar bateria, então o plugin busca a posição ao abrir o livro e ao acordar o aparelho.
- A conexão é testada pelo KOReader resolvendo um nome na internet. Um servidor só de rede local funciona, mas a rede precisa ter acesso à internet para o KOReader considerar que está online.

## Desenvolvimento

```
pdsl.koplugin/
  _meta.lua        nome e descrição do plugin
  main.lua         menu, login, ganchos do leitor e sincronização
  pdslbrowser.lua  telas do catálogo e da publicação
  pdslapi.lua      cliente HTTP do PDSL
  pdslcore.lua     regras puras: datas, localizadores, partes, OPF
tests/
  core_test.lua         testes de pdslcore (sem rede)
  api_test.lua          pdslapi contra o servidor de referência
  run_integration.sh    sobe o servidor, importa exemplos e roda api_test.lua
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
