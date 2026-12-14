# QwenBridge — Mod Overview

**English** | [Русский](guide.rus.md)

A client-side mod for Minecraft 26.3 (Fabric). The mod is **client-only**: no server side required.

## What the mod does

1. Keeps the last **n** chat messages in memory (n is configurable in the config file). History resets on world join: every world (server or singleplayer) has its own context.
2. If a message appears in chat containing one of the mention markers (`config.prefix` + one of `config.mention`; by default `@` + `qwen`), the client sends a request to the model and replies in chat.
3. There is also a special "ask everyone" marker — `config.prefix + config.all` (by default `@all`): the mod sends one request — the system prompt from `ai_models/summarize.md` plus all personalities from `config.mention` (each as a separate message: name + its system prompt) — and writes the model's reply into chat, briefly describing every character.
4. The request goes to the llama.cpp server (OpenAI-compatible API, `POST {apiUrl}v1/chat/completions`): system prompt + chat history + the message itself. The system prompt is taken from the file `config/qwenbridge/ai_models/<mention>.md` — marker name **without prefix** + `.md`; if the file is missing, the request goes without a system prompt. The request sets the thinking mode (`config.thinking`: "off" — don't think, "low" — briefly reason) and limits reply length (`max_tokens`, `temperature`). Model reasoning arrives in a separate field `reasoning_content` and never reaches chat — only the final answer; reasoning is shown as an overlay in blocks of up to `config.maxOverlayMessageLength` characters (see the `ai/ReasoningOverlay.java` section below).
5. The reply **streams**: as soon as ~256 characters accumulate for chat (Minecraft's message length limit), they are sent into chat; if the answer is shorter — it is sent whole when the stream stops. A long answer is split into several messages of ~256 characters, so the entire answer reaches chat, not just its beginning.

## Project structure

```
src/client/java/ru/obabok/qwenbridge/client/
├── QwenBridgeClient.java             # client entrypoint: config, chat & world-join events, markers; queue of main-thread tasks (#queueChat)
├── ai/
│   ├── AiResponder.java              # llama.cpp requests (HTTP) + SSE stream of answers into chat
│   └── ReasoningOverlay.java          # reasoning buffer and overlay sender thread
├── chat/
│   ├── ChatHistory.java               # ring memory of the last n messages
│   └── ChatText.java                  # text cleanup before output (markers, control characters)
├── commands/
│   └── QwenBridgeCommands.java         # /qwenbridge command tree + autocomplete
├── config/
│   └── ModConfig.java                 # loading/saving config/qwenbridge.json and ai_models/ prompts
└── screens/
    ├── HistoryScreen.java             # chat history screen (clear button)
    └── AiScreen.java                  # AI personality create/edit screen (mention + system prompt)

src/main/resources/
├── assets/qwenbridge/icon.png         # mod icon (fabric.mod.json references it via "icon")
└── fabric.mod.json                    # mod metadata: id, dependencies, entrypoints; environment is "client" — no server side, hence no mixins and no src/main/java
```

### `QwenBridgeClient.java` (client)

Entry point of the client code (`ClientModInitializer.onInitializeClient()`): holds the config and history, creates the response components — `AiResponder` (constructor takes this class as its first argument so chat output can be queued on the main thread) and `ReasoningOverlay`. Also defines the constant `MOD_ID = "qwenbridge"` and the mod logger `LOGGER` (`LoggerFactory.getLogger(MOD_ID)`):

1. Loads the config via `ModConfig.load()`.
2. Sets the history limit: `history.setLimit(config.historySize)`. The public method `reload()` (the `/qwenbridge reload` command) does the same and additionally injects the new config into `AiResponder`/`ReasoningOverlay` via their `setConfig(...)`, so components don't stay on the old config.
3. Clears history on world join (`ClientPlayConnectionEvents.JOIN` → `history.clear()`): server and singleplayer each get their own context.
4. Subscribes to chat events (Fabric API, package `net.fabricmc.fabric.api.client.message.v1`):
   - `ClientReceiveMessageEvents.CHAT` — player messages: every incoming message is added to history in the format `nick: text` (the sender name comes from `profile.name()`, or "?" when `profile == null`); if the text contains a marker — `AiResponder.respond(text, marker)` is called. The neural network answer comes back into chat from that same player together with its name and team: `trimReply()` searches for the pattern "~&lt;маркер&gt; отвечает: " in the text and writes into history the text starting at this pattern — everything before it (player name and team) is erased, so the model can tell its own answers apart from player messages;
   - `ClientReceiveMessageEvents.GAME` — server system messages (not player messages): added to history as-is; if the text contains a marker — `AiResponder.respond(text, marker)` is called too. Overlay messages (`isOverlay == true`) are skipped: they don't enter history and don't trigger an answer.
   - The method `matchedMarker(text)` returns the first marker found in the text **case-insensitively**: it checks `config.prefix + config.all` first (the "ask everyone" marker), then `config.prefix + one of config.mention`; the marker itself (`config.all` or a personality name) or `null` is returned. It determines which system prompt goes to the model and whether the poll of all personalities should run.
5. Defers screen opening to the next tick: the method `openScreen(Screen)` puts a ready screen into the `pendingScreen` field, and the `ClientTickEvents.END_CLIENT_TICK` handler opens it via `client.setScreenAndShow(...)` — chat closes itself after executing a command and erases a screen opened directly from `executes()`.
6. Queues main-thread tasks: the method `queueChat(Runnable)` adds a task to the `pendingChat` queue (`ConcurrentLinkedQueue`), and the same `END_CLIENT_TICK` handler drains it — background threads (the HTTP worker of `AiResponder`) write chat output through this queue instead of calling `sendSystemMessage()` directly, because a direct call from a background thread throws «Rendersystem called from wrong thread» during glyph bake (`RenderSystem.assertOnRenderThread`).
7. Registers the `/qwenbridge` command tree by calling `QwenBridgeCommands.register(this)` (see the section below).

The public accessors `getConfig()` and `getHistory()` provide the current config and history — used by the commands class and screens. The public constant `REPLY_MARK = "~"` is the prefix of the neural network answer in chat, "~&lt;маркер&gt; отвечает: "; both `trimReply()` (erasing the player name from history) and `AiResponder` (writing the prefix into answers) use it.

### `commands/QwenBridgeCommands.java`

Registers the `/qwenbridge` command with branches `reload`, `history` (+ `clear`), `ai add`, `ai delete <mention>`, and `ai edit <mention>` (Fabric API, package `net.fabricmc.fabric.api.client.command.v2`, `ClientCommandRegistrationCallback` + `ClientCommands`). All mod state comes from `QwenBridgeClient`:

- `reload` — calls `client.reload()` (re-reads `qwenbridge.json` and the `ai_models/` folder via `ModConfig.load()`, resets the history limit, injects the new config into `AiResponder`/`ReasoningOverlay`) and writes "Конфиг qwenbridge перечитан" ("config reloaded") to chat;
- `history` — puts a ready history screen (`HistoryScreen`) into `client.openScreen(...)`; opening is deferred to the next tick (see `QwenBridgeClient#openScreen`) because chat closes itself after executing a command and erases a screen opened directly from `executes()`;
- `history clear` — clears history via `client.getHistory().clear()` and writes "История очищена" ("history cleared") to chat;
- `ai add` / `ai edit <mention>` — open the AI personality create/edit screen (`AiScreen`, see below) the same deferred way through `client.openScreen(...)`; `edit` first checks that the personality exists in the config (`indexOfMention()`), otherwise writes "Личность «X» не найдена" ("personality 'X' not found") to chat;
- `ai delete <mention>` — removes the name from `config.mention`, saves the config and writes "Личность «X» удалена" ("personality 'X' deleted"); the prompt file `ai_models/<mention>.md` stays on disk (a deliberate choice — a backup in case it is added again); if the name is not in the config — "Личность «X» не найдена";
- the `<mention>` argument of `delete`/`edit` has autocomplete over all personality names from the config: `mentionSuggester(client)` returns a `SuggestionProvider<FabricClientCommandSource>` that filters names by the typed prefix case-insensitively.

### `ai/AiResponder.java`

Builds requests to llama.cpp and streams answers into chat; holds references to the config (setter `setConfig()` — for `/qwenbridge reload`), history (`ChatHistory`) and the reasoning buffer (`ReasoningOverlay`). The constructor takes `QwenBridgeClient` as its first argument: all chat output goes through it via `client.queueChat(...)` so tasks run on the main game thread at `END_CLIENT_TICK` (see `queueChat()` above).

1. `respond(text, marker)` builds a request and sends it through `java.net.http.HttpClient` in a separate thread (reading the stream blocks the thread):
   - if the marker equals `config.all` — the "ask everyone" algorithm runs (`respondAll()`, see below) in a separate thread;
   - otherwise the system prompt is read from disk on every answer via `ModConfig.readPrompt(marker)` (`ai_models/<mention>.md`): file edits reach requests without restarting the game; if the file is missing — no system message is included (a small protection);
   - request body: `messages` = system prompt (if any) + chat history as one message + the message itself; plus `model`, `max_tokens` (reply length limit), `temperature`, `stream: true`, and `chat_template_kwargs` from `thinkingKwargs()` — the thinking mode depends on `config.thinking`: "off" turns off both `enable_thinking` and `reasoning_effort` (the server complains about a conflict between `enable_thinking=false` and `reasoning_effort != "off"` — verified on the server), any other value (e.g. "low") enables thinking with that intensity;
   - header `Authorization: Bearer <config.apiKey>`;
   - URL — `config.apiUrl` + `v1/chat/completions`; the method `endpoint()` normalizes a trailing slash in `apiUrl`, so the slash doesn't matter;
   - timeouts: `HttpClient` is built with `connectTimeout(CONNECT_TIMEOUT)` (**10 s**) for opening the TCP connection, and every request gets `.timeout(RESPONSE_TIMEOUT)` (**60 s**). Without them a dead host or a silent server would leave the worker thread hanging forever.
2. Before sending a request, `configProblem()` validates the config: if `apiUrl` is empty or isn't an address of the form `http://…` (otherwise `HttpRequest.newBuilder()` throws "URI with undefined scheme" and kicks the player), or `model`/`apiKey` are missing — no request is sent, and the player gets a system message with the reason: "Запрос не отправлен — apiUrl не задан […]. Проверь config/qwenbridge/qwenbridge.json". All found problems are listed in one message.
3. `sendResponse()` parses the server reply: on status **200** the body streams into chat via `streamReply()`, otherwise the server's error text (e.g. "model not found" or "invalid API key", truncated to 300 characters — `ERROR_LIMIT`) goes to the player instead of an answer. Failures are communicated **only through chat, never logged**: a `ConnectException` gets its own message from `connectProblem(apiUrl)` — «Не удалось соединиться с &lt;apiUrl&gt; — сервер llama.cpp выключен или адрес неверный» (the server is off or the address is wrong); other `IOException`/`RuntimeException` get the general «Не удалось получить ответ от &lt;apiUrl&gt;».
4. All error messages are output by `sendError()` — **to this player only**: the task is queued with `client.queueChat(...)` (runs on the main game thread), the text is cleaned by `ChatText.sanitize(config, text)` (markers are cut out so a system message doesn't loop chat handling), split into chunks of `CHAT_LIMIT` characters and sent via `player.sendSystemMessage(...)` — unlike `sendChat()`, other players never see the connection data.
5. `respondAll()` — the "ask everyone" algorithm: one request via `allBody(summary)` — the system prompt from `ai_models/summarize.md` (read via `ModConfig.readSummarize()`) plus one message per personality from `config.mention` (`name\nits prompt`; if the prompt file is missing — the personality is skipped). The trigger message text is not part of the request. In the "@all" request thinking is off (`enable_thinking: false`, `reasoning_effort: "off"`) — regardless of `config.thinking` the personalities don't think. Config validation and reply parsing are the same (`configProblem()` + `sendResponse()`).
6. `streamReply()` reads an SSE stream (`data: {...}` lines) and collects `delta.content` fragments:
   - the request marker is passed to `streamReply()` and written at the very beginning of the answer — prefix "~&lt;маркер&gt; отвечает: " (for "@all" the marker is `config.all`) — so history shows it is a neural network answer;
   - as soon as 256 characters accumulate (`CHAT_LIMIT`) — they are sent to chat and stream reading continues;
   - when the stream finishes — the remainder shorter than `CHAT_LIMIT` characters is sent.
   Result: a long answer reaches chat entirely, split into messages of ~256 characters.
   If the stream breaks mid-answer (`IOException` — e.g. llama.cpp died during generation), the player gets «Не удалось прочитать ответ от &lt;apiUrl&gt;» via `sendError()` instead of a log entry.
   In addition, `delta.reasoning_content` fragments (model reasoning) are immediately sent to `ReasoningOverlay.append(...)` — buffer and timing live inside it.
7. `sendChat()` — if there is a network connection (`client.getConnection() != null`), sends text into chat via `getConnection().sendChat(...)`, queued through `client.queueChat(...)` so it runs on the main game thread (see `queueChat()` above). The packet `serverbound/minecraft:chat` holds at most `CHAT_LIMIT` characters per line (Utf8String), so long text is split into messages of `CHAT_LIMIT` characters — otherwise Netty throws EncoderException "String too big" and kicks the client. Before sending, the text is cleaned by `ChatText.sanitize(config, text)` (see below): control characters (CONTROL and FORMAT categories) are removed, all markers (`config.prefix` + `config.mention`) are cut out **case-insensitively** — otherwise an answer contains a marker (e.g. "@Qwen"), the chat event calls `respond()` again and you get an infinite loop ("answers itself").

### `ai/ReasoningOverlay.java`

- `append(text)` — puts model reasoning into the overlay buffer: text is concatenated in `buffer` (fragments arrive word by word — each one alone isn't worth displaying), and if the sender thread isn't running, it is started.
- The sender thread (`sendBlocks()`) takes a block of no more than `config.maxOverlayMessageLength` characters from the buffer once per second (default **50**, minimum 1), cleans it via `ChatText.sanitize(config, block)` and outputs it through `client.player.sendOverlayMessage(Component.literal(...))` when `player != null`; when the buffer empties — it stops, and the next call to `append()` restarts it. Called from `streamReply()` (background thread).

### `chat/ChatText.java`

- Static method `sanitize(config, text)` — text cleanup before outputting to chat or overlay: removes control characters (CONTROL and FORMAT categories), cuts out all markers (`config.prefix` + `config.mention`) **case-insensitively**, collapses repeated spaces into one and trims edge whitespace. Used in `AiResponder.sendChat()` and `ReasoningOverlay`.

### `config/ModConfig.java`

- Config fields:
  - `historySize` (int, default **20**) — how many recent messages to keep in memory;
  - `prefix` (String, default **`@`**) — prefix of the mention marker (the `@` character in `@qwen`);
  - `mention` (**array of strings**, default **`["qwen"]`**) — mention markers for the client **without prefix**: each marker has its own system prompt in the `ai_models/` folder;
  - `all` (String, default **`all`**) — "ask everyone" marker: with `prefix + all` (e.g. `@all`) all personalities go in one request, and the answer briefly describes each character;
  - `apiUrl` (String, default **empty**) — base address of the llama.cpp server; set manually in the config;
  - `apiKey` (String, default **empty**) — API key for the `Authorization` header;
  - `model` (String, default **empty**) — model name on the server (see `GET /v1/models`);
  - `maxTokens` (int, default **1024**) — reply length limit in tokens;
  - `temperature` (double, default **0.6**) — sampling temperature for requests to the server;
  - `thinking` (String, default **`off`**) — whether personalities think before answering: "off" — don't think, "low" — briefly reason (any other value goes into `reasoning_effort`, e.g. "medium"). Reasoning doesn't reach chat — only the final answer. Only affects requests to a single personality (mention): "@all" always goes without thinking.
  - `maxOverlayMessageLength` (int, default **50**) — maximum length of a reasoning block in the overlay: thoughts are output via `sendOverlayMessage()` in blocks no longer than this value;
- Config folder: `config/qwenbridge/` inside the game directory (`FabricLoader.getInstance().getConfigDir()`). Contains:
  - `qwenbridge.json` — the config itself;
  - `ai_models/` — system prompts: a file named after the marker (without prefix) with extension `.md` (e.g. `ai_models/qwen.md`) is read entirely and sent as a `system` message when a chat message contains that marker. In addition, `ai_models/summarize.md` lives there — the system prompt for the "ask everyone" algorithm.
- `load()` — reads `qwenbridge.json` via Gson; if the file is missing, creates it with default values; on read error — logs a warning and uses defaults. Then `ensurePromptFiles(config)` checks the `ai_models/` folder: for each marker whose prompt file is missing, an **empty file** named after the marker (without prefix) + `.md` is created (the user fills it in later). Only marker files are created automatically — `summarize.md` must be added manually.
- `readPrompt(mention)` — reads a marker's system prompt from `ai_models/<mention>.md`; if the file is missing — returns `null`, and the request goes without a system prompt (a small protection). Called by `respond()` on every answer so that file edits are read live.
- `readSummarize()` — reads the summarizer prompt from `ai_models/summarize.md`; if the file is missing — `null` (the summary request goes without a system prompt).
- `save()` — writes pretty-print JSON via Gson.

Example of `qwenbridge.json`:

```json
{
  "historySize": 20,
  "prefix": "@",
  "mention": ["qwen"],
  "all": "all",
  "apiUrl": "",
  "apiKey": "",
  "model": "",
  "maxTokens": 1024,
  "temperature": 0.6,
  "thinking": "off",
  "maxOverlayMessageLength": 50
}
```

Example of `ai_models/qwen.md`:

```markdown
You are Qwen, an AI assistant in a Minecraft chat.
Answer briefly in Russian: no longer than two or three sentences.
No long lists or headings.
Never use CJK (Chinese) characters.
Don't insert English words inside Russian sentences unless they are variable names, commands, or code terms.
Chat history is context: you may use it, but there's no need to answer every question from it.
The last message is the very question that needs answering.
Talk the way you are talked to: if someone was rude or swore — answer the same (swearing allowed); if asked politely — answer politely.
```

### `chat/ChatHistory.java`

- An `ArrayDeque<String>` with a size limit (`limit`).
- `setLimit(int)` — changes the limit and trims history if the current size is larger.
- `add(String)` — appends a message to the end and evicts the oldest one when the limit is exceeded.
- `getMessages()` — returns a copy of history (old → new).
- `clear()` — clears history; called on world join (`ClientPlayConnectionEvents.JOIN`) and by the `/qwenbridge history clear` command.

### `screens/HistoryScreen.java`

- Chat history screen: opened by the `/qwenbridge history` command, closed with Esc.
- Extends `net.minecraft.client.gui.screens.Screen`; the constructor takes a `ChatHistory` (reference to the mod's history) and sets the title "История" ("History").
- In `init()` it creates an "Очистить историю" ("Clear history") button (`Button.builder(...).bounds(...)` centered at the bottom of the screen) via `addRenderableWidget(...)`; clicking calls `history.clear()`.
- In `extractRenderState(...)` (after `super` — widget rendering) it draws the title and all history messages: long lines are cut to screen width (`font.plainSubstrByWidth(...)`), if there are more messages than fit — they aren't drawn behind the button; with empty history — "История пуста" ("History is empty") centered in gray.

### `screens/AiScreen.java`

- AI personality create/edit screen: opened by `/qwenbridge ai add` (new personality) and `/qwenbridge ai edit <mention>` (editing an existing one), closed with "Отмена" ("Cancel") or Esc.
- Extends `net.minecraft.client.gui.screens.Screen`; the constructor takes a `ModConfig` and the name of the edited personality (`null` — creating a new one); title is "Создание ИИ"/"Редактирование ИИ" ("Create AI"/"Edit AI"). In edit mode the name field and prompt text box are pre-filled: name from the command argument, prompt via `ModConfig.readPrompt(mention)`.
- In `init()` it creates widgets via `addRenderableWidget(...)`: a `EditBox` "Mention" (personality name without prefix), a large `MultiLineEditBox` for the system prompt (width almost full screen, height — as much as fits between labels and buttons, no more than the constant `MAX_PROMPT_BOX_HEIGHT`) and two buttons centered at the bottom: "Создать"/"Сохранить" ("Create"/"Save") and "Отмена" ("Cancel"). Labels "Mention" and "Системный промпт" ("System prompt") are drawn in `extractRenderState(...)` above the corresponding fields (coordinates via widget `getX()`/`getY()`).
- `setInitialFocus()`: when creating — focus goes to the name field; when editing — to the prompt text box (the name is already filled).
- The "Создать"/"Сохранить" button calls `save()`: checks for a non-empty name and uniqueness among other personalities case-insensitively; then writes the prompt file `ai_models/<mention>.md` (`Files.writeString`, UTF-8), on rename deletes the old file, adds/replaces the name in `config.mention` and saves the config via `config.save()`. The report ("Личность «X» создана" — "personality 'X' created", "Изменения сохранены" — "changes saved") goes to chat via `getConnection().sendChat(...)`; on error (empty name, duplicate, write error) the screen stays open — the user can fix the data.
- The "Отмена" button simply closes the screen (`gui.setScreen(null)`) without saving.

## Important details of Minecraft 26.3 / Fabric API

- The client class is called `net.minecraft.client.Minecraft` (not `MinecraftClient` as in older versions).
- `GameProfile` from authlib became a **record**: the name is taken via `profile.name()`, not `getName()`.
- Chat event in Fabric API 0.169+: `ClientReceiveMessageEvents.CHAT` (previously it was `ClientChatMessageEvents`). The `CHAT` event catches only player messages; server system messages arrive via `ClientReceiveMessageEvents.GAME`.
- Sending a chat message: `Minecraft.getInstance().getConnection().sendChat(String)`.
- Outputting thoughts to overlay: `Minecraft.getInstance().player.sendOverlayMessage(Component)` — `client.player` is a `LocalPlayer`, the method is declared in `Player`/`LocalPlayer`.
- Opening a screen: `Minecraft.getInstance().setScreenAndShow(Screen)` (26.3 has no separate `setScreen`). Screen rendering is not `render(GuiGraphics, ...)` but `extractRenderState(net.minecraft.client.gui.GuiGraphicsExtractor, int, int, float)`; text is drawn via `graphics.text(Font, ...)`/`centeredText(...)`. Buttons are created with `Button.builder(Component, onPress).bounds(x, y, w, h).build()` and added to the screen via `addRenderableWidget(...)` (widgets are rendered by `super.extractRenderState`).
- A screen opened from a command typed in chat closes immediately: `ChatScreen` on Enter first executes the command (`handleChatInput` → `sendCommand`), then closes itself via `gui.setScreen(null)` — and the just-opened screen is erased. Therefore opening a screen from a command should be deferred to the next tick (`ClientTickEvents.END_CLIENT_TICK`).
- The packet `serverbound/minecraft:chat` holds at most 256 characters per line (Utf8String): long text must be split into messages, otherwise Netty kicks the client with EncoderException "String too big".

## Build and run

```bash
./gradlew build       # build the jar
./gradlew runClient   # run the client with the mod (game directory is in run/)
```

`build.gradle` sets the argument `--username ObabokIde` for the client run (`runs.client`) — the client opens already logged in under that name.

After the first launch, a folder `run/config/qwenbridge/` appears with the files `qwenbridge.json` and the subfolder `ai_models/` (an empty file for each marker; `summarize.md` is created manually).
