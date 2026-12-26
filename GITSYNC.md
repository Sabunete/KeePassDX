# KeePassDX Sync

Fork pessoal do [KeePassDX](https://github.com/Kunzisoft/KeePassDX) que mantém o cofre `.kdbx`
em sincronia com um repositório **privado** do GitHub.

## O que muda em relação ao KeePassDX

- **Tela "Sincronizar com GitHub"**, no menu da tela inicial, da tela de senha e da gaveta do cofre aberto.
- **Ao abrir o cofre**, o app baixa a versão do GitHub antes de ler o arquivo, se ela for mais nova.
- **Depois de salvar** (criar, editar ou apagar uma senha), o app envia o arquivo ao GitHub.
- **Botões** "Baixar do GitHub" e "Enviar ao GitHub" para fazer na hora.
- **Conflito:** se o cofre mudou no GitHub e no aparelho desde a última sincronização, nada é
  sobrescrito. A tela mostra o conflito e oferece três saídas:
  1. usar a do GitHub (a do aparelho vai antes para o repositório como `cofre-conflito-…kdbx`);
  2. manter a do aparelho e enviar por cima (a do GitHub continua no histórico do repositório);
  3. salvar a do GitHub em outro arquivo e juntar as duas com o menu **Mesclar de…** do KeePassDX.
- O app ganhou a permissão de **internet**, usada só para falar com `api.github.com`.
- O pacote é `com.kunzisoft.keepass.libre.gitsync` e o nome é "KeePassDX Sync", então ele instala
  ao lado do KeePassDX oficial sem conflito.

O token do GitHub fica cifrado com uma chave do Android Keystore e o arquivo de configurações
fica fora dos backups do Android. Nada disso vai para o código.

## 1. Criar o repositório do cofre

1. No GitHub, **New repository**, nome por exemplo `meu-cofre`, marque **Private**.
2. Marque "Add a README" (o repositório precisa de pelo menos um commit e de um branch `main`).
3. Não suba nada mais: o app cria o `cofre.kdbx` no primeiro envio.

## 2. Criar o token (com acesso só a esse repositório)

1. GitHub > foto do perfil > **Settings** > **Developer settings** > **Personal access tokens** >
   **Fine-grained tokens** > **Generate new token**.
2. **Expiration:** o prazo que preferir (quando vencer, gere outro e cole no app).
3. **Repository access:** **Only select repositories** e escolha só o `meu-cofre`.
4. **Permissions** > **Repository permissions** > **Contents: Read and write**. Nada mais.
5. Gere e copie o token (começa com `github_pat_`). Ele só aparece uma vez.

## 3. Gerar o APK (sem Android Studio)

1. No seu fork, abra a aba **Actions**. Na primeira vez, aperte o botão verde para ativar os workflows.
2. Escolha **Gerar APK** > **Run workflow**.
3. Quando terminar (uns 10 minutos), abra a execução e baixe o arquivo **KeePassDX-Sync** em
   *Artifacts*. É um `.zip` com o `.apk` dentro.
4. No celular, abra o `.apk` e permita instalar de fontes desconhecidas para o app que abriu o arquivo.

### Assinatura fixa (recomendado)

Sem configurar nada, o APK sai com uma assinatura de teste que muda a cada execução, e para
atualizar é preciso desinstalar antes. Para o APK instalar por cima do anterior:

1. No fork: **Settings** > **Secrets and variables** > **Actions** > **New repository secret**.
2. Nome `SIGNING_PASSWORD`, valor uma senha longa inventada por você (guarde no seu gerenciador).
3. Rode **Gerar APK** de novo. Na primeira vez ele cria a chave de assinatura, cifra com essa senha
   e guarda no repositório como `signing/gitsync.jks.enc`. Sem a senha, o arquivo não serve para nada.

## 4. Configurar no celular

1. Abra o app > menu > **Sincronizar com GitHub**.
2. Preencha `seu-usuário/meu-cofre`, branch `main`, arquivo `cofre.kdbx` e cole o token.
   Toque **Salvar configurações** e depois **Testar conexão**.
3. Escolha o arquivo do cofre neste aparelho:
   - **Já tem o cofre no celular:** "Escolher arquivo existente" e depois **Enviar ao GitHub**.
   - **O cofre já está no GitHub:** "Criar arquivo novo para receber o cofre", depois
     **Baixar do GitHub** e **Abrir este cofre**.

## Atualizar com o KeePassDX original

No GitHub, na página do fork, use **Sync fork** para trazer as correções do KeePassDX. As mudanças
desta sincronização ficam quase todas na pasta `app/src/main/java/com/kunzisoft/keepass/gitsync`,
então costumam juntar sem conflito.
