# PocketAgent

Agente de IA nativo para Android, escrito em Kotlin + Jetpack Compose. Roda inteiramente no aparelho, sem servidor externo: fala direto com provedores de LLM, executa ferramentas na pasta de trabalho escolhida e guarda sessões, mensagens, memórias e permissões em um banco Room local.

## O que faz

- **Provedores de LLM** com streaming (SSE) e tool calling:
  - OpenAI compatível (`/chat/completions`): OpenAI, OpenRouter, DeepSeek, Groq, Ollama, LM Studio e afins;
  - Google Gemini (`streamGenerateContent`), incluindo partes de raciocínio (`thought`).
- **Loop agêntico** (`AgentOrchestrator`): histórico da sessão + prompt de sistema + schemas das ferramentas → stream do modelo → gravação em tempo real de texto, raciocínio e ferramentas → execução das ferramentas → resultado devolvido ao modelo, até uma resposta final, erro, interrupção ou 16 rodadas.
- **Permissões** por risco da ferramenta:
  - `LOW` (leitura): executa direto;
  - `WRITE`, `EXEC`, `DEVICE`: mostra cartão **Permitir** (uma vez), **Sempre** (grava em `always_permissions`) ou **Rejeitar**.
- **Serviço em primeiro plano** (`AgentForegroundService`) durante execuções: notificação persistente com botão **Parar** e status de "aguardando permissão". Ao sair do app, a execução continua.
- **Ferramentas modulares** (`ToolRegistry`):
  - arquivos restritos à pasta de trabalho: `fs_list`, `fs_read`, `fs_write`, `fs_edit`, `fs_search`, `fs_delete`;
  - web: `web_fetch` (HTML limpo em texto, entidades decodificadas, limite de 2 MB) e `http_request` (GET/POST/PUT/PATCH/DELETE/HEAD, headers, corpo, timeout);
  - memória persistente: `memory_save`, `memory_list`, `memory_read`.
- **Pasta de trabalho**: diretório interno do app por padrão, ou qualquer pasta escolhida via Storage Access Framework (SAF/DocumentFile). Caminhos absolutos e `..` são rejeitados.
- **Interface**: lista de sessões local, chat com markdown (títulos, listas numeradas sem bullet duplicado, énfase, código inline e blocos com copiar), raciocínio recolhível, cartões de ferramenta expansíveis, auto-scroll em mensagens longas e tela de configurações.
- **Segurança local**: API key cifrada com AES/GCM por chave do Android Keystore; `android:allowBackup="false"`; dados em Room (`pocketagent.db`).

## Requisitos

- Android 8.0+ (API 26), alvo API 35.
- Para compilar: GitHub Actions (CI) ou JDK 17 + Android SDK 35 + Gradle 8.9.
- Uma API key de um provedor (OpenAI, OpenRouter, DeepSeek, Groq, Gemini...) ou endpoint local (Ollama/LM Studio) sem key.

## Build pelo GitHub Actions

O workflow `.github/workflows/android.yml` roda `testDebugUnitTest`, `lintDebug` e `assembleDebug` a cada push/PR na `main`.

1. Aba **Actions** → workflow **Android CI** → aguarde o job verde.
2. Baixe o artefato `pocketagent-debug` (contém `app-debug.apk`).
3. Instale no celular (`adb install app-debug.apk` ou transferindo o APK).

Build manual:

```bash
gradle :app:testDebugUnitTest :app:lintDebug :app:assembleDebug
```

## Usando o app

1. Abra o PocketAgent. Sem provedor configurado, ele abre **Configurações**.
2. Escolha o provedor, informe a **API key**, **URL base** e **modelo** (os padrões do provedor são preenchidos; endpoints locais como `http://127.0.0.1:11434/v1` não exigem key).
3. Opcionalmente escolha uma **pasta de trabalho** via seletor de pastas do Android. Sem escolha, o agente usa `filesDir/workspace`.
4. Salve. A lista de sessões abre automaticamente.
5. Crie uma **Nova sessão** e converse. A primeira mensagem vira o título da sessão.
6. Quando uma ferramenta de risco pedir permissão, o cartão aparece acima do campo de mensagem. O botão **Parar** no topo (ou na notificação) interrompe a execução e marca ferramentas em andamento como interrompidas.

Para endpoints locais (Ollama, LM Studio), use `http://127.0.0.1:<porta>/v1` no mesmo aparelho ou o IP da máquina na rede; `network_security_config.xml` permite tráfego HTTP em claro para esse caso.

## Estrutura

```text
app/src/main/java/dev/pocketagent/app/
├── PocketAgentApp.kt            Application + AppContainer
├── MainActivity.kt              Activity Compose + permissão de notificação (API 33+)
├── core/
│   ├── AppContainer.kt          DI manual: Room, OkHttp, SettingsStore, registry, orquestrador
│   ├── Errors.kt                mensagens de erro amigáveis
│   ├── agent/
│   │   ├── AgentOrchestrator.kt loop agêntico, permissões, histórico e runs
│   │   └── AgentForegroundService.kt  serviço/notificação persistente
│   └── tools/
│       ├── AgentTool.kt         interface, ToolRegistry, helpers de JSON Schema
│       ├── Workspace.kt         LocalWorkspace e SafWorkspace (DocumentFile)
│       ├── FsTools.kt           fs_list, fs_read, fs_write, fs_edit, fs_search, fs_delete
│       ├── WebTools.kt          web_fetch, http_request, limpeza de HTML
│       └── MemoryTools.kt       memory_save, memory_list, memory_read
├── data/
│   ├── AgentConfig.kt           provedores e regras de configuração
│   ├── SecretCipher.kt          AES/GCM no Android Keystore
│   ├── SettingsStore.kt         DataStore (provedor, URL, modelo, API key cifrada, pasta)
│   ├── model/Models.kt          Session, ChatMessage, MessagePart, ToolStatus...
│   ├── store/Stores.kt          AgentStore, MemoryStore, PermissionStore
│   ├── db/                      Room: entidades, DAOs, AppDatabase, implementações
│   └── llm/
│       ├── LlmModels.kt         eventos, mensagens, LlmProvider/Factory
│       ├── OpenAiCompatibleProvider.kt  SSE + tool_calls + fallback JSON
│       ├── GeminiProvider.kt           streamGenerateContent + functionCall
│       └── LlmProviderFactory.kt       fábrica de rede
└── ui/
    ├── AppNav.kt                Navigation Compose (start em settings ou sessions)
    ├── LocalContainer.kt        acesso ao container
    ├── theme/Theme.kt           Material 3 claro/escuro
    ├── common/                  Ui + formatação de datas
    ├── settings/                configuração de provedor e pasta
    ├── sessions/                lista/criação/exclusão de sessões (Room)
    └── chat/                    chat, ViewModel, Markdown parser/renderer
app/src/test/java/dev/pocketagent/app/
├── core/TestSupport.kt          fakes em memória (store, memória, permissões, provedor)
├── core/agent/AgentOrchestratorTest.kt
├── core/tools/FsToolsTest.kt
└── ui/chat/MarkdownParserTest.kt
```

## Testes

- `AgentOrchestratorTest`: resposta em texto, ferramenta `LOW` sem permissão com replay do resultado, `WRITE` com Permissão uma vez/Sempre/Rejeitar, ferramenta desconhecida, `Parar` durante execução e durante espera de permissão, erro do provedor.
- `FsToolsTest`: escrita/leitura/listagem paginada, append, edição única/ambígua/`replace_all`, busca recursiva ignorando `node_modules`, exclusão recursiva e rejeição de caminhos absolutos/`..`.
- `MarkdownParserTest`: títulos com `#` exigindo espaço, listas ordenadas sem bullet duplicado, `_` em snake_case, ênfase, código, aspas.

## Segurança e privacidade

- A API key é cifrada com AES/GCM usando uma chave gerada e mantida no Android Keystore (alias `pocketagent_secrets`); o DataStore guarda apenas IV + texto cifrado em Base64.
- `android:allowBackup="false"`: dados do app (banco, preferências, pasta interna) não entram no backup do Android.
- Ferramentas de arquivo só aceitam caminhos relativos à raiz configurada; symlinks não são seguidos na exclusão; `LocalWorkspace` valida o caminho canônico.
- Páginas baixadas são limitadas em tamanho e convertidas em texto antes de voltar ao modelo; requisições HTTP têm timeout configurável.
- O release usa `isMinifyEnabled` e `isShrinkResources`; o APK do CI é debug, assinado com a chave de debug do runner.

## Limitações / próximos passos

- Extensões previstas na arquitetura: `code_runtime` (execução de código/terminal) e `device_control` (controle do aparelho) entram como novos `ToolModule` registrados no `ToolRegistry`.
- Ainda não há anexos, multimídia, múltiplas abas de conversa simultâneas na UI (o orquestrador já suporta runs por sessão) nem editor de memórias.
- Markdown cobre o essencial; links não são clicáveis.
- O `AgentForegroundService` usa `foregroundServiceType="dataSync"`; em Android 15+ o sistema limita execuções longas desse tipo.
