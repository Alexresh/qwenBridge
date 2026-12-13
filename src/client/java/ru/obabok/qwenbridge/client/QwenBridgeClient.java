package ru.obabok.qwenbridge.client;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.List;

import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.suggestion.SuggestionProvider;

import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.command.v2.ClientCommandRegistrationCallback;
import net.fabricmc.fabric.api.client.command.v2.ClientCommands;
import net.fabricmc.fabric.api.client.command.v2.FabricClientCommandSource;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.message.v1.ClientReceiveMessageEvents;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayConnectionEvents;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;
import ru.obabok.qwenbridge.QwenBridge;

public class QwenBridgeClient implements ClientModInitializer {
	/** Ограничение на длину сообщения в чате Minecraft (символов). */
	private static final int CHAT_LIMIT = 256;

	/**
	 * Префикс ответа нейросети в чате: «~&lt;маркер&gt; отвечает: ». Модель видит в истории
	 * свои ответы под этим префиксом и отличает их от сообщений игрока (ник слева).
	 */
	private static final String REPLY_MARK = "~";

	private static final Gson GSON = new Gson();

	private ModConfig config;
	private final ChatHistory history = new ChatHistory();
	private final HttpClient http = HttpClient.newHttpClient();

	/**
	 * Экран, который открыть на следующем тике вместо {@code executes()} команды: чат, из которого
	 * выполнена команда, закрывается сам после её выполнения ({@code ChatScreen} вызывает
	 * {@code setScreen(null)}), и открытый прямо из команды экран тут же затирается. Поэтому
	 * открытие откладываем до {@code END_CLIENT_TICK}. Команды: {@code history}, {@code ai add},
	 * {@code ai edit <mention>}.
	 */
	private Screen pendingScreen;

	/** Накопленные размышления, ожидающие отправки в оверлей (склеиваются внутри {@code sendOverlay}). */
	private final StringBuilder overlayBuffer = new StringBuilder();
	private final Object overlayLock = new Object();
	/** Поток-отправитель: раз в секунду берёт блок из {@link #overlayBuffer} и выводит в оверлей. */
	private Thread overlaySender;

	@Override
	public void onInitializeClient() {
		config = ModConfig.load();
		history.setLimit(config.historySize);

		// Сброс истории при входе в мир: на сервере и в одиночной игре — свой контекст.
		ClientPlayConnectionEvents.JOIN.register((listener, sender, client) -> history.clear());

		// Экран открывается здесь, а не прямо в команде: чат закрывается сам после выполнения
		// команды и затирает экран, открытый из {@code executes()}.
		ClientTickEvents.END_CLIENT_TICK.register(client -> {
			if (pendingScreen != null) {
				Screen screen = pendingScreen;
				pendingScreen = null;
				client.setScreenAndShow(screen);
			}
		});

		ClientReceiveMessageEvents.CHAT.register((message, playerChatMessage, profile, chatType, timestamp) -> {
			String text = message.getString();
			// Ответ нейросети приходит из чата вместе с именем игрока и его team:
			// в историю пишем только «~маркер отвечает: ...», всё до паттерна стираем.
			String reply = trimReply(text);
			if (reply != null) {
				history.add(reply);
			} else {
				String sender = profile != null ? profile.name() : "?";
				history.add(sender + ": " + text);
			}

			String marker = matchedMarker(text);
			if (marker != null) {
				respond(text, marker);
			}
		});

		// Системные сообщения сервера (не сообщения игроков) — тоже в историю.
		ClientReceiveMessageEvents.GAME.register((message, overlay) -> {
			if(overlay) return;
			String text = message.getString();
			history.add(text);
			String marker = matchedMarker(text);
			if (marker != null) {
				respond(text, marker);
			}
		});

		// Команды /qwenbridge reload | history | history clear | ai add | ai delete <mention> | ai edit <mention>.
		ClientCommandRegistrationCallback.EVENT.register((dispatcher, buildContext) ->
				dispatcher.register(ClientCommands.literal("qwenbridge")
						.then(ClientCommands.literal("reload").executes(ctx -> {
							config = ModConfig.load();
							history.setLimit(config.historySize);
							ctx.getSource().sendFeedback(Component.literal("Конфиг qwenbridge перечитан"));
							return 1;
						}))
						// «history» открывает экран истории, «history clear» очищает её.
						.then(ClientCommands.literal("history")
								.executes(ctx -> {
									pendingScreen = new HistoryScreen(history); // открытие — на следующем тике (см. поле)
									return 1;
								})
								.then(ClientCommands.literal("clear").executes(ctx -> {
									history.clear();
									ctx.getSource().sendFeedback(Component.literal("История очищена"));
									return 1;
								})))
						// «ai» — управление ИИ-личностями: создание, удаление и правка (конфиг + файлы промптов в ai_models/).
						.then(ClientCommands.literal("ai")
								.then(ClientCommands.literal("add").executes(ctx -> {
									pendingScreen = new AiScreen(config, null); // новая личность — экран создания
									return 1;
								}))
								// «delete» убирает имя из конфига и сохраняет его; файл промпта остаётся на диске.
								.then(ClientCommands.literal("delete")
										.then(ClientCommands.argument("mention", StringArgumentType.word())
												.suggests(mentionSuggester()) // автодополнение по именам личностей из конфига
												.executes(ctx -> {
													String mention = StringArgumentType.getString(ctx, "mention");
													int idx = indexOfMention(mention);
													if (idx == -1) {
														ctx.getSource().sendFeedback(Component.literal("Личность «" + mention + "» не найдена"));
														return 0;
													}
													String[] updated = new String[config.mention.length - 1];
													int j = 0;
													for (int i = 0; i < config.mention.length; i++) {
														if (i != idx) {
															updated[j++] = config.mention[i];
														}
													}
													config.mention = updated;
													config.save(); // qwenbridge.json записан (файл промпта остаётся на диске)
													ctx.getSource().sendFeedback(Component.literal("Личность «" + mention + "» удалена"));
													return 1;
												})))
								// «edit» открывает экран правки: имя и текущий промпт уже заполнены.
								.then(ClientCommands.literal("edit")
										.then(ClientCommands.argument("mention", StringArgumentType.word())
												.suggests(mentionSuggester()) // автодополнение по именам личностей из конфига
												.executes(ctx -> {
													String mention = StringArgumentType.getString(ctx, "mention");
													if (indexOfMention(mention) == -1) {
														ctx.getSource().sendFeedback(Component.literal("Личность «" + mention + "» не найдена"));
														return 0;
													}
													pendingScreen = new AiScreen(config, mention); // правка существующей — экран редактирования
													return 1;
												})))))
					);
	}

	/** Индекс имени личности в конфиге или {@code -1}, если такой личности нет. */
	private int indexOfMention(String mention) {
		for (int i = 0; i < config.mention.length; i++) {
			if (config.mention[i].equals(mention)) {
				return i;
			}
		}
		return -1;
	}

	/** Автодополнение аргумента {@code <mention>} для команд {@code ai delete}/{@code ai edit}: все имена личностей из конфига. */
	private SuggestionProvider<FabricClientCommandSource> mentionSuggester() {
		return (ctx, builder) -> {
			String typed = builder.getRemainingLowerCase(); // что уже набрано после имени аргумента
			for (String mention : config.mention) {
				if (mention.toLowerCase().startsWith(typed)) {
					builder.suggest(mention);
				}
			}
			return builder.buildFuture();
		};
	}

	/**
	 * Первый маркер в тексте без учёта регистра: {@code prefix + config.all} (маркер
	 * «спросить всех») или {@code prefix + один из config.mention}. Возвращается сам
	 * маркер ({@code config.all} либо имя маркера) — по нему {@code respond()} решает,
	 * запускать ли опрос всех личностей.
	 */
	private String matchedMarker(String text) {
		String lower = text.toLowerCase();
		if (lower.contains((config.prefix + config.all).toLowerCase())) {
			return config.all;
		}
		for (String mention : config.mention) {
			if (lower.contains((config.prefix + mention).toLowerCase())) {
				return mention;
			}
		}
		return null;
	}

	/**
	 * Ищет вхождение паттерна ответа нейросети «~&lt;маркер&gt; отвечает: » (маркер — {@code config.all}
	 * либо один из {@code config.mention}) и возвращает текст, начиная с этого паттерна: всё,
	 * что было до него (имя игрока и его team), стирается. Если паттерна нет — {@code null}.
	 */
	private String trimReply(String text) {
		if (text.startsWith(REPLY_MARK + config.all + " отвечает:")) {
			return text;
		}
		for (String mention : config.mention) {
			int idx = text.indexOf(REPLY_MARK + mention + " отвечает:");
			if (idx != -1) {
				return text.substring(idx);
			}
		}
		return null;
	}

	/**
	 * Отправляет запрос модели (системный промпт маркера + история чата + сообщение) и
	 * отвечает в чат: ответ разбивается на сообщения не длиннее {@value #CHAT_LIMIT}
	 * символов — полные фрагменты отправляются по мере накопления, остаток при остановке стрима.
	 */
	private void respond(String text, String marker) {
		if (config.all.equals(marker)) {
			// «@all» — один запрос со всеми личностями. Чтение стрима блокирует
			// поток, поэтому выносим в отдельный поток, чтобы не блокировать игру.
			Thread worker = new Thread(this::respondAll, "QwenBridge-HTTP");
			worker.setDaemon(true);
			worker.start();
			return;
		}
		// Системный промпт читаем с диска при каждом ответе: правки файлов в
		// ai_models/ должны попадать в запрос без перезапуска игры. Если файла
		// нет — запрос уходит без системного промпта (небольшая защита).
		String systemPrompt = ModConfig.readPrompt(marker);

		HttpRequest request = HttpRequest.newBuilder(endpoint())
				.header("Authorization", "Bearer " + config.apiKey)
				.header("Content-Type", "application/json")
				.POST(HttpRequest.BodyPublishers.ofString(requestBody(text, systemPrompt, history.getMessages()), StandardCharsets.UTF_8))
				.build();

		// Чтение стримингового ответа блокирует поток, поэтому выносим его в отдельный поток.
		Thread worker = new Thread(() -> {
			try (InputStream body = http.send(request, HttpResponse.BodyHandlers.ofInputStream()).body()) {
				streamReply(body, marker);
			} catch (InterruptedException e) {
				Thread.currentThread().interrupt();
			} catch (IOException | RuntimeException e) {
				QwenBridge.LOGGER.warn("Не удалось получить ответ от {}", config.apiUrl, e);
			}
		}, "QwenBridge-HTTP");
		worker.setDaemon(true);
		worker.start();
	}

	/**
	 * Алгоритм «@all»: один запрос модели — системный промпт из {@code summarize.md}
	 * плюс все личности (каждая как отдельное сообщение: имя + её системный промпт).
	 * Текст сообщения-триггера игнорируется: модель кратко описывает всех персонажей.
	 */
	private void respondAll() {
		String summary = ModConfig.readSummarize();
		HttpRequest request = HttpRequest.newBuilder(endpoint())
				.header("Authorization", "Bearer " + config.apiKey)
				.header("Content-Type", "application/json")
				.POST(HttpRequest.BodyPublishers.ofString(allBody(summary), StandardCharsets.UTF_8))
				.build();

		// Чтение стримингового ответа блокирует поток, поэтому выносим его в отдельный поток.
		Thread worker = new Thread(() -> {
			try (InputStream body = http.send(request, HttpResponse.BodyHandlers.ofInputStream()).body()) {
				streamReply(body, config.all);
			} catch (InterruptedException e) {
				Thread.currentThread().interrupt();
			} catch (IOException | RuntimeException e) {
				QwenBridge.LOGGER.warn("Не удалось получить ответ от {}", config.apiUrl, e);
			}
		}, "QwenBridge-HTTP");
		worker.setDaemon(true);
		worker.start();
	}

	/**
	 * Тело запроса «@all»: системный промпт из {@code summarize.md} + по сообщению
	 * на каждую личность ({@code имя\nеё промпт}). Текст сообщения-триггера не входит в запрос.
	 */
	private String allBody(String summary) {
		JsonArray messages = new JsonArray();
		if (summary != null) {
			messages.add(chatMessage("system", summary));
		}
		for (String mention : config.mention) {
			String prompt = ModConfig.readPrompt(mention);
			if (prompt == null) {
				continue; // файла промпта нет — личность в запрос не включается
			}
			messages.add(chatMessage("user", mention + "\n" + prompt));
		}

		// «@all» — раздумий нет: личности не думают независимо от config.thinking.
		JsonObject kwargs = new JsonObject();
		kwargs.addProperty("enable_thinking", false);
		kwargs.addProperty("reasoning_effort", "off");

		JsonObject body = new JsonObject();
		body.addProperty("model", config.model);
		body.addProperty("stream", true);
		body.addProperty("max_tokens", config.maxTokens);
		body.addProperty("temperature", config.temperature);
		body.add("messages", messages);
		body.add("chat_template_kwargs", kwargs);
		return body.toString();
	}

	/** {@code apiUrl} + путь OpenAI-совместимого эндпоинта чата. */
	private URI endpoint() {
		String base = config.apiUrl.endsWith("/") ? config.apiUrl : config.apiUrl + "/";
		return URI.create(base + "v1/chat/completions");
	}

	/** Тело запроса: системный промпт, переданный контекст и само сообщение. */
	private String requestBody(String text, String systemPrompt, List<String> context) {
		JsonArray messages = new JsonArray();
		if (systemPrompt != null) {
			messages.add(chatMessage("system", systemPrompt));
		}
		if (!context.isEmpty()) {
			messages.add(chatMessage("user", "История чата:\n" + String.join("\n", context)));
		}
		if (text != null) {
			messages.add(chatMessage("user", text));
		}

		JsonObject kwargs = thinkingKwargs();

		JsonObject body = new JsonObject();
		body.addProperty("model", config.model);
		body.addProperty("stream", true);
		body.addProperty("max_tokens", config.maxTokens);
		body.addProperty("temperature", config.temperature);
		body.add("messages", messages);
		body.add("chat_template_kwargs", kwargs);
		return body.toString();
	}

	private JsonObject chatMessage(String role, String content) {
		JsonObject message = new JsonObject();
		message.addProperty("role", role);
		message.addProperty("content", content);
		return message;
	}

	/**
	 * {@code chat_template_kwargs} для запроса к одной личности (mention): размышления
	 * включаются, если в конфиге задан {@code thinking} (например, «low» — кратко
	 * обдумывать); при «off» (или пустом значении) личности не думают. Сервер ругается
	 * на конфликт {@code enable_thinking=false} с {@code reasoning_effort != "off"},
	 * поэтому «off» гасит оба параметра. Запрос «@all» уходит без раздумий всегда
	 * (см. {@link #allBody(String)}).
	 */
	private JsonObject thinkingKwargs() {
		String effort = config.thinking == null ? "" : config.thinking.trim().toLowerCase();
		boolean think = !effort.isEmpty() && !"off".equals(effort);
		JsonObject kwargs = new JsonObject();
		kwargs.addProperty("enable_thinking", think);
		kwargs.addProperty("reasoning_effort", think ? effort : "off");
		return kwargs;
	}
	/**
	 * Читает SSE-стрим из llama.cpp и складывает фрагменты {@code delta.content}.
	 * Ответ целиком разбивается на сообщения не длиннее {@value #CHAT_LIMIT}
	 * символов: полные фрагменты отправляются в чат по мере накопления,
	 * остаток — при завершении стрима.
	 * Размышления ({@code delta.reasoning_content}) сразу уходят в {@link #sendOverlay(String)} —
	 * буфер и отсчёт времени (раз в секунду) живут внутри {@code sendOverlay()}.
	 * Ответ начинается с префикса «~&lt;маркер&gt; отвечает: » — чтобы в истории было видно,
	 * что это ответ нейросети, а не сообщения игрока.
	 */
	private void streamReply(InputStream body, String marker) {
		StringBuilder reply = new StringBuilder();
		// Префикс ответа нейросети: «~игорь отвечает: » — маркер берётся из запроса.
		reply.append(REPLY_MARK + marker + " отвечает: ");
		int sent = 0; // сколько символов уже отправлено в чат
		try (BufferedReader reader = new BufferedReader(new InputStreamReader(body, StandardCharsets.UTF_8))) {
			String line;
			while ((line = reader.readLine()) != null) {
				if (!line.startsWith("data: ")) {
					continue;
				}
				String data = line.substring(6).trim();
				if (data.equals("[DONE]")) {
					break;
				}
				JsonObject chunk = GSON.fromJson(data, JsonObject.class);
				JsonArray choices = chunk.getAsJsonArray("choices");
				if (choices == null || choices.isEmpty()) {
					continue;
				}
				JsonObject delta = choices.get(0).getAsJsonObject().getAsJsonObject("delta");
				if (delta == null) {
					continue;
				}
				// Размышления модели: сразу склеиваются в буфере — отправитель вынимает их по одному блоку в секунду.
				if (delta.has("reasoning_content") && !delta.get("reasoning_content").isJsonNull()) {
					sendOverlay(delta.get("reasoning_content").getAsString());
				}
				if (!delta.has("content") || delta.get("content").isJsonNull()) {
					continue;
				}
				reply.append(delta.get("content").getAsString());
				if (reply.length() - sent >= CHAT_LIMIT) {
					sendChat(reply.substring(sent, sent + CHAT_LIMIT));
					sent += CHAT_LIMIT;
				}
			}
		} catch (IOException e) {
			QwenBridge.LOGGER.warn("Не удалось прочитать ответ от {}", config.apiUrl, e);
		}
		// Отправляем остаток, не набравший CHAT_LIMIT символов.
		while (sent < reply.length()) {
			sendChat(reply.substring(sent, Math.min(sent + CHAT_LIMIT, reply.length())));
			sent += CHAT_LIMIT;
		}
	}

	private void sendChat(String text) {
		Minecraft client = Minecraft.getInstance();
		if (client.getConnection() == null) {
			return;
		}
		String clean = sanitize(text);
		// Пакет serverbound/minecraft:chat держит не более CHAT_LIMIT символов в строке
		// (Utf8String, max 256): длинный текст рвём на сообщения, иначе Netty бросает
		// EncoderException «String too big» и кикнет клиента.
		for (int i = 0; i < clean.length(); i += CHAT_LIMIT) {
			client.getConnection().sendChat(clean.substring(i, Math.min(i + CHAT_LIMIT, clean.length())));
		}
	}

	/**
	 * Кладёт размышления модели в буфер оверлея: текст склеивается в {@link #overlayBuffer}
	 * (фрагменты приходят по словам — отдельно каждый не выводятся), а поток-отправитель
	 * ({@link #sendOverlayBlocks()}) раз в секунду берёт из буфера блок не длиннее
	 * {@code config.maxOverlayMessageLength} символов и выводит его через
	 * {@code player.sendOverlayMessage()}. Если отправитель не работает — запускается.
	 */
	private void sendOverlay(String text) {
		synchronized (overlayLock) {
			overlayBuffer.append(text);
			if (overlaySender == null || !overlaySender.isAlive()) {
				overlaySender = new Thread(this::sendOverlayBlocks, "QwenBridge-Overlay");
				overlaySender.setDaemon(true);
				overlaySender.start();
			}
		}
	}

	/**
	 * Цикл отправителя: раз в секунду берёт из {@link #overlayBuffer} блок не длиннее
	 * {@code config.maxOverlayMessageLength} символов и выводит его в оверлей. Когда
	 * буфер опустеет — поток останавливается; следующий вызов {@code sendOverlay()}
	 * запускает его заново. Вызывается из фонового потока.
	 */
	private void sendOverlayBlocks() {
		int limit = Math.max(1, config.maxOverlayMessageLength);
		while (true) {
			String block;
			synchronized (overlayLock) {
				if (overlayBuffer.isEmpty()) {
					return; // буфер пуст — отправитель останавливается
				}
				block = overlayBuffer.substring(0, Math.min(limit, overlayBuffer.length()));
				overlayBuffer.delete(0, block.length());
			}
			Minecraft client = Minecraft.getInstance();
			if (client.player != null) {
				client.player.sendOverlayMessage(Component.literal(sanitize(block)));
			}
			try {
				Thread.sleep(1000); // следующий блок — через секунду
			} catch (InterruptedException e) {
				return;
			}
		}
	}

	/**
	 * Убирает управляющие символы (категии CONTROL и FORMAT) — модель иногда
	 * их выдает, а сервер роняет клиента с «Illegal characters in chat».
	 * Также вырезает все маркеры ({@code config.prefix} + {@code config.mention})
	 * независимо от регистра: иначе ответ содержит маркер (например, «@Qwen»),
	 * событие чата снова вызывает {@code respond()} — «отвечает сам себе».
	 */
	private String sanitize(String text) {
		// Вырезаем все маркеры без учёта регистра: иначе ответ содержит маркер,
		// событие чата снова вызывает respond() и получается бесконечный цикл.
		String lower = text.toLowerCase();
		for (String mention : config.mention) {
			String marker = (config.prefix + mention).toLowerCase();
			if (marker.isEmpty()) {
				continue; // пустой маркер: indexOf("") всегда 0 — зациклит цикл
			}
			int idx;
			while ((idx = lower.indexOf(marker)) != -1) {
				text = text.substring(0, idx) + text.substring(idx + marker.length());
				lower = text.toLowerCase();
			}
		}
		StringBuilder clean = new StringBuilder(text.length());
		for (int i = 0; i < text.length(); i++) {
			char c = text.charAt(i);
			int type = Character.getType(c);
			if (type != Character.CONTROL && type != Character.FORMAT) {
				clean.append(c);
			}
		}

		// Схлопываем повторяющиеся пробелы в один и убираем краевые пробелы
		String result = clean.toString();
		StringBuilder collapsed = new StringBuilder(result.length());
		boolean prevSpace = false;
		for (int i = 0; i < result.length(); i++) {
			char c = result.charAt(i);
			if (c == ' ') {
				if (!prevSpace || collapsed.isEmpty()) { // не дублируем и не начинаем с пробела
					collapsed.append(c);
				}
				prevSpace = true;
			} else {
				collapsed.append(c);
				prevSpace = false;
			}
		}
		return collapsed.toString().trim();
	}


	public ChatHistory getHistory() {
		return history;
	}
}