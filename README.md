# PocketAgent

Cliente Android nativo para o agente de código **opencode** (API v2). Construído em Kotlin + Jetpack Compose, conversa com um servidor `opencode serve` rodando no próprio aparelho (Termux) ou em outra máquina da rede.

## O que faz

- Conecta a um servidor opencode v2 com autenticação Basic (`opencode` + senha do servidor).
- Lista, cria e exclui sessões.
- Chat com streaming via SSE:
  - texto do assistente com markdown leve (títulos, listas, negrito, itálico, código inline e blocos de código com botão copiar);
  - raciocínio (recolhível);
  - cartões de ferramentas expansíveis com entrada, saída e erro;
- Aprovação de permissões: **Permitir** (uma vez), **Sempre**, **Rejeitar**.
- Interromper execução em andamento.
- Reconexão automática do SSE com backoff (1s → 10s), `Last-Event-ID` na retomada e pausa do stream quando o app vai para segundo plano.

## Requisitos

- Android 8.0+ (API 26).
- Servidor opencode v2 acessível (Termux no mesmo aparelho ou outro host).
- Para compilar: apenas GitHub Actions; ou Android Studio/JDK 17 com SDK Android 35.

## 1. Servidor no Termux

O opencode oficial é compilado para glibc e não roda direto no Termux (Bionic). Use o build `opencode-bionic`:

```bash
curl -fsSL https://raw.githubusercontent.com/bd-loser/opencode-bionic/main/repo-setup.sh | bash
```

Depois:

```bash
opencode serve --hostname 0.0.0.0 --port 4096
```

O terminal imprime algo como:

```text
server listening on http://127.0.0.1:4096
server password <senha-gerada>
```

- **Mesmo aparelho:** use `http://127.0.0.1:4096`. O loopback é compartilhado entre apps Android, então o app alcança o servidor do Termux.
- **Outro aparelho na mesma rede:** use `http://IP_DO_SERVIDOR:4096` (por isso `--hostname 0.0.0.0`). A senha continua obrigatória.
- Evite que o Android mate o Termux: rode `termux-wake-lock` e desative a otimização de bateria para o Termux.
- A senha só é impressa ao iniciar; copie e cole no app.

## 2. Build do APK pelo GitHub Actions

O repositório não inclui o Gradle wrapper; o workflow usa Gradle 8.9 via `gradle/actions/setup-gradle`.

```bash
cd pocketagent
git init
git add .
git commit -m "PocketAgent MVP"
git branch -M main
git remote add origin https://github.com/SEU_USUARIO/pocketagent.git
git push -u origin main
```

No GitHub:

1. Aba **Actions** → workflow **Android CI** → aguarde o job verde.
2. Baixe o artefato `pocketagent-debug` (contém `app-debug.apk`).
3. Instale no celular (transferindo o APK ou via `adb install app-debug.apk`).

Testes unitários e lint rodam no mesmo workflow (`testDebugUnitTest` + `lintDebug`).

Build manual (máquina com JDK 17 + Android SDK 35 + Gradle 8.9):

```bash
gradle :app:testDebugUnitTest :app:lintDebug :app:assembleDebug
```

## 3. Usando o app

1. Abra o PocketAgent.
2. **URL do servidor:** `http://127.0.0.1:4096` (mesmo aparelho) ou o IP do servidor.
3. **Senha do servidor:** a senha impressa pelo `opencode serve`.
4. Toque em **Conectar**.
5. Crie uma sessão (**Nova sessão**) e converse. Quando o agente pedir permissão para uma ferramenta, o cartão aparece acima do campo de mensagem.

## Endpoints usados

| Ação | Requisição |
|---|---|
| Info do servidor | `GET /api/info` |
| Listar sessões | `GET /api/session?limit=50&order=desc&parentID=null` |
| Criar sessão | `POST /api/session` |
| Detalhe da sessão | `GET /api/session/{id}` |
| Excluir sessão | `DELETE /api/session/{id}` |
| Mensagens | `GET /api/session/{id}/message?order=asc&limit=200` |
| Enviar prompt | `POST /api/session/{id}/prompt` com `{"text": "..."}` |
| Interromper | `POST /api/session/{id}/interrupt` |
| Permissões pendentes | `GET /api/permission/request` |
| Responder permissão | `POST /api/session/{id}/permission/{requestID}/reply` com `{"decision":"once\|always\|reject"}` |
| Eventos (SSE) | `GET /api/event` |

Autenticação: `Authorization: Basic base64("opencode:" + senha)`. Se o campo de senha já contiver `usuario:senha`, o app envia como está; se começar com `Bearer `, envia direto.

### Eventos tratados

- `session.text.started` / `delta` / `ended`
- `session.reasoning.started` / `delta` / `ended`
- `session.tool.input.started` / `delta` / `ended`, `session.tool.called` / `success` / `failed`
- `session.execution.started` / `succeeded` / `failed` / `interrupted` e `session.status`
- `session.idle`, `session.renamed`, `session.deleted`
- `permission.asked` / `permission.replied`

O estado final da conversa é sempre ressincronizado por `GET .../message` ao terminar uma execução, então eventos perdidos durante uma queda de conexão não deixam o chat preso.

## Estrutura

```text
app/src/main/java/dev/pocketagent/app/
├── PocketAgentApp.kt        Application + AppContainer
├── MainActivity.kt          Activity Compose (edge-to-edge)
├── core/
│   ├── AppContainer.kt      Json, SettingsStore, OpenCodeApi
│   └── Errors.kt            mensagens de erro amigáveis
├── data/
│   ├── SettingsStore.kt     DataStore (URL + senha)
│   └── api/
│       ├── ApiModels.kt     modelos + parsers JSON tolerantes
│       └── OpenCodeApi.kt   OkHttp REST + SSE
└── ui/
    ├── AppNav.kt            Navigation Compose
    ├── LocalContainer.kt    acesso ao container
    ├── theme/Theme.kt       Material 3 claro/escuro
    ├── common/              Ui + formatação de datas
    ├── connect/             conexão ao servidor
    ├── sessions/            lista/criação/exclusão de sessões
    └── chat/                chat, ViewModel de streaming e markdown
```

## Renomear o app

- `settings.gradle.kts`: `rootProject.name`
- `app/build.gradle.kts`: `namespace`, `applicationId`, `versionName`
- `app/src/main/res/values/strings.xml`: `app_name`
- Pacote Kotlin: renomeie `dev/pocketagent/app` e os `package`/imports (Android Studio: Refactor → Rename).

## Segurança

- O token/senha do servidor é guardado cifrado com AES/GCM por uma chave do Android Keystore (o DataStore só contém IV + texto cifrado). Valores antigos em texto puro são migrados na primeira leitura.
- `android:allowBackup="false"`: os dados do app não saem no backup do Android.
- O release usa `isMinifyEnabled` e `isShrinkResources`; o APK do CI é debug.

## Limitações do MVP / próximos passos

- Anexos de arquivos, troca de modelo/agente, comandos, diff, fork e compactação ainda não estão na UI.
- Sem notificações em background nem serviço persistente.
- Markdown cobre o essencial; links não são clicáveis.
- O APK de debug é assinado com a chave de debug do CI; para distribuição gere um release assinado.
