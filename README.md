# QwenBridge

**English** | [Русский](README.rus.md)

> [!WARNING]
> This mod is fully vibe-coded: all code and documentation were written by an AI model, not a human.

A client-side mod for Minecraft 26.3 (Fabric) that plugs AI personalities into the in-game chat. No server side required — everything lives on the client.

## What it does

- Keeps the last **n** chat messages in memory (configurable); each world has its own context.
- If a message contains a mention marker (`@qwen` and others, configurable), the mod sends a request to the llama.cpp model (OpenAI-compatible API) and streams the answer into the chat.
- The "ask everyone" marker (`@all`) — one request in which all AI personalities take part; the reply briefly describes each character.
- Personality system prompts live in `config/qwenbridge/ai_models/<name>.md` and are read on the fly — file edits reach requests without restarting the game.
- Model reasoning is shown as a separate overlay; only the final answer goes into the chat.

## Configuration

After the first launch, a `config/qwenbridge/` folder appears with the file `qwenbridge.json`:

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

Fill in `apiUrl` (the llama.cpp server address), `apiKey`, and `model` — without them no requests to the model will be sent. Put each personality's prompt in `ai_models/<name>.md`, and the summarizer prompt in `ai_models/summarize.md`.

## Commands

- `/qwenbridge reload` — re-read the config and the `ai_models/` folder;
- `/qwenbridge history` / `history clear` — view or clear the chat history;
- `/qwenbridge ai add` / `ai edit <mention>` — create or edit an AI personality (name + system prompt);
- `/qwenbridge ai delete <mention>` — remove a personality from the config.

## Build & run

```bash
./gradlew build       # build the jar
./gradlew runClient   # run the client with the mod (game directory is in run/)
```

A detailed description of the mod lives in [guide.md](guide.md); see also its [Russian version](guide.rus.md).

## License

See [LICENSE](LICENSE).
