# Automação de releases (GitHub Actions)

Dois workflows prontos:

| Arquivo | Quando roda | O que faz |
|---|---|---|
| `ci.yml` | a cada push/PR na `main` (e manual) | roda os 64 testes (`mvn test`) e confere a sintaxe do plugin |
| `release.yml` | ao **publicar uma release** (e manual, só para testar) | compila o app, monta os 4 pacotes e envia para a release |

O que o `release.yml` gera e anexa à release:

1. `PalcoStudio-Windows-x64.zip` — jar + libs JavaFX win, JRE Temurin 21, VLC 3.0.21 portátil, yt-dlp, ffmpeg 7.1, `Palco Studio.exe` (compilado do `packaging/launcher/launcher.c`), `Iniciar Palco Studio.bat`, `LEIA-ME-WINDOWS.txt`, `plugin/`, `licencas/`.
2. `PalcoStudio-Linux-x64.zip` — jar + libs JavaFX linux, yt-dlp (Linux), `iniciar-palco-studio.sh`, `LEIA-ME-LINUX.txt`, `plugin/`.
3. `PalcoStudio-Plugin-<versão>.zip` — plugin do navegador (gerado por `plugin/build.sh`).
4. `PalcoStudio-<versão>-fontes.zip` — código-fonte (`git archive` da tag).

O `<versão>` vem da tag da release (ex.: tag `v1.1.0` → arquivos `...-1.1.0...`).

## Ativar (uma vez só)

O GitHub só aceita arquivos de workflow enviados por quem tem a permissão **Workflows**; o conector usado para publicar o repositório não tem essa permissão. Por isso os arquivos estão nesta pasta — falta só movê-los para `.github/workflows/` pela interface do GitHub (2 minutos):

1. Abra [ci/github-actions/ci.yml](../ci.yml) no GitHub e clique no lápis (**Edit this file**).
2. No campo do nome do arquivo (em cima do editor), troque `ci/github-actions/ci.yml` por `.github/workflows/ci.yml`.
3. Clique em **Commit changes** (pode commitar direto na `main`).
4. Repita para o `release.yml`: abra [ci/github-actions/release.yml](../release.yml), lápis, troque o caminho para `.github/workflows/release.yml`, **Commit changes**.

Pronto: a aba **Actions** do repositório passa a mostrar os workflows **CI** e **Release**.

> Alternativa por linha de comando, num clone do repositório com um token que tenha a permissão *Workflows* (um PAT clássico com escopo `workflow`, por exemplo):
>
> ```bash
> git mv ci/github-actions/ci.yml .github/workflows/ci.yml
> git mv ci/github-actions/release.yml .github/workflows/release.yml
> git commit -m "CI: ativa os workflows" && git push
> ```

## Como usar

- **Publicar uma versão nova:** crie uma release com uma tag nova (ex.: `v1.1.0`) em [Releases → Draft a new release](https://github.com/eudesjustino/palco-studio/releases/new) e clique em **Publish release**. O workflow **Release** roda sozinho (~10 min), monta os 4 ZIPs e os anexa à release. Não é preciso enviar arquivo nenhum à mão.
- **Testar antes:** aba **Actions → Release → Run workflow** (escolha a branch `main`). Nesse modo ele só monta os pacotes e os guarda como *artifacts* do run (7–14 dias), sem publicar nada.
- **Versão:** o nome dos arquivos usa a tag; o app dentro do pacote é a versão do `pom.xml`. Se a tag e o `pom.xml` estiverem diferentes, o run mostra um aviso amarelo e o resumo registra as duas.
- Um envio novo para a mesma tag cancela a execução anterior (`concurrency: cancel-in-progress`).

## O que é baixado em cada build

| Componente | Origem |
|---|---|
| JRE Temurin 21 (Windows x64) | `api.adoptium.net/v3/binary/latest/21/ga/windows/x64/jre/hotspot/normal/eclipse` |
| VLC 3.0.21 (win64) | `get.videolan.org/vlc/3.0.21/win64/vlc-3.0.21-win64.zip` |
| yt-dlp | `github.com/yt-dlp/yt-dlp/releases/latest/download/yt-dlp(.exe)` |
| ffmpeg 7.1 essentials (win64) | `github.com/GyanD/codexffmpeg/releases/download/7.1/ffmpeg-7.1-essentials_build.zip` |

As URLs ficam no bloco `env:` do `release.yml` — para trocar a versão do VLC ou do ffmpeg, basta editar ali.
