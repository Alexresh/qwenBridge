package ru.obabok.qwenbridge.client.ai;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.ConnectException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;

import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

import net.minecraft.client.Minecraft;
import net.minecraft.network.chat.Component;
import ru.obabok.qwenbridge.client.QwenBridgeClient;
import ru.obabok.qwenbridge.client.chat.ChatHistory;
import ru.obabok.qwenbridge.client.chat.ChatText;
import ru.obabok.qwenbridge.client.config.ModConfig;

/**
 * Отправляет запросы модели llama.cpp (OpenAI-совместимый API) и стримит ответ в чат:
 * ответ разбивается на сообщения не длиннее {@value #CHAT_LIMIT} символов — полные фрагменты
 * отправляются по мере накопления, остаток при остановке стрима. Размышления модели
 * ({@code delta.reasoning_content}) уходят в {@link ReasoningOverlay}.
 */
public class AiResponder {
	/** Ограничение на длину сообщения в чате Minecraft (символов). */
	private static final int CHAT_LIMIT = 256;

	/** Сколько символов тела ошибки сервера показывать в чат. */
	private static final int ERROR_LIMIT = 300;

	/** Сколько ждать открытия TCP-соединения с сервером ({@code connectTimeout}). Хост может быть выключен или сеть отвалилась — без таймаута поток висел бы вечно. */
	private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(10);

	/** Сколько ждать получения ответа от сервера ({@code timeout} запроса). Без него — тот же «вечный» случай: сервер принял соединение, но молчит. */
	private static final Duration RESPONSE_TIMEOUT = Duration.ofSeconds(60);

	/**
	 * Текст ошибки соединения для чата ({@link ConnectException} — сервер выключен или сеть отвалилась): вместо общего «не удалось получить ответ» говорим игроку прямо, что соединиться не удалось. Стек-трейс в лог больше не пишем — этот случай и так виден по сообщению в чате.
	 */
	private static String connectProblem(String apiUrl) {
		return "Не удалось соединиться с " + apiUrl + " — сервер llama.cpp выключен или адрес неверный";
	}

	private static final Gson GSON = new Gson();

	private final QwenBridgeClient client;
	private ModConfig config;
	private final ChatHistory history;
	private final ReasoningOverlay overlay;
	private final HttpClient http = HttpClient.newBuilder()
			.connectTimeout(CONNECT_TIMEOUT)
			.build();

	public AiResponder(QwenBridgeClient client, ModConfig config, ChatHistory history, ReasoningOverlay overlay) {
		this.client = client;
		this.config = config;
		this.history = history;
		this.overlay = overlay;
	}

	/** Перечитанный конфиг ({@code /qwenbridge reload}) подставляется сюда. */
	public void setConfig(ModConfig config) {
		this.config = config;
	}

	/**
	 * Отправляет запрос модели (системный промпт маркера + история чата + сообщение) и
	 * отвечает в чат: ответ разбивается на сообщения не длиннее {@value #CHAT_LIMIT}
	 * символов — полные фрагменты отправляются по мере накопления, остаток при остановке стрима.
	 */
	public void respond(String text, String marker) {
		if (config.all.equals(marker)) {
			// «@all» — один запрос со всеми личностями. Чтение стрима блокирует
			// поток, поэтому выносим в отдельный поток, чтобы не блокировать игру.
			Thread worker = new Thread(this::respondAll, "QwenBridge-HTTP");
			worker.setDaemon(true);
			worker.start();
			return;
		}

		String problem = configProblem();
		if (problem != null) {
			sendError(problem); // не задан apiUrl/model/apiKey — объясняем игроку, а не падаем с исключением
			return;
		}

		// Системный промпт читаем с диска при каждом ответе: правки файлов в
		// ai_models/ должны попадать в запрос без перезапуска игры. Если файла
		// нет — запрос уходит без системного промпта (небольшая защита).
		String systemPrompt = ModConfig.readPrompt(marker);

		HttpRequest request = HttpRequest.newBuilder(endpoint())
				.timeout(RESPONSE_TIMEOUT)
				.header("Authorization", "Bearer " + config.apiKey)
				.header("Content-Type", "application/json")
				.POST(HttpRequest.BodyPublishers.ofString(requestBody(text, systemPrompt, history.getMessages()), StandardCharsets.UTF_8))
				.build();

		// Чтение стримингового ответа блокирует поток, поэтому выносим его в отдельный поток.
		Thread worker = new Thread(() -> {
			try {
				sendResponse(marker, http.send(request, HttpResponse.BodyHandlers.ofInputStream()));
			} catch (InterruptedException e) {
				Thread.currentThread().interrupt();
			} catch (ConnectException e) { // сервер выключен или адрес неверный — объясняем игроку прямо, а не общим «не удалось получить ответ»
				sendError(connectProblem(config.apiUrl));
			} catch (IOException | RuntimeException e) { // остальное игрок видит в чате; в лог дублировать не нужно
				sendError("Не удалось получить ответ от " + config.apiUrl);
			}
		}, "QwenBridge-HTTP");
		worker.setDaemon(true);
		worker.start();
	}

	/**
	 * Проверка конфига перед отправкой запроса: {@code apiUrl} должен быть задан и
	 * содержать адрес вида {@code http://…} (иначе {@link HttpRequest#newBuilder} кинется
	 * «URI with undefined scheme» и кикнет игрока), {@code model} и {@code apiKey} —
	 * заполнены. Возвращает текст причины, почему запрос не отправлен (уходит игроку
	 * через {@link #sendError(String)}), либо {@code null}, если всё задан.
	 */
	private String configProblem() {
		StringBuilder problems = new StringBuilder();
		if (isBlank(config.apiUrl)) {
			problems.append("apiUrl не задан");
		} else if (!hasHttpScheme(config.apiUrl)) {
			problems.append("apiUrl неверный — нужен полный адрес вида http://localhost:8080");
		}
		if (isBlank(config.model)) {
			problems.append(problems.isEmpty() ? "" : "; ").append("model не задана");
		}
		if (isBlank(config.apiKey)) {
			problems.append(problems.isEmpty() ? "" : "; ").append("apiKey не задан");
		}
		if (problems.length() == 0) {
			return null;
		}
		return "Запрос не отправлен — " + problems
				+ ". Проверь config/qwenbridge/qwenbridge.json";
	}

	private static boolean isBlank(String s) {
		return s == null || s.isBlank();
	}

	/** У адреса есть схема {@code http://} или {@code https://}? Иначе {@link URI#create(String)} кинет исключение на мусорном тексте. */
	private static boolean hasHttpScheme(String url) {
		try {
			String scheme = URI.create(url).getScheme();
			return "http".equalsIgnoreCase(scheme) || "https".equalsIgnoreCase(scheme);
		} catch (IllegalArgumentException e) {
			return false; // строка не разобралась в URI — адрес неверный
		}
	}

	/**
	 * Отвечает на запрос: при {@code 200} стримит тело в чат, иначе пишет причину ошибки
	 * сервера (например, «модель не найдена» или «неверный API-ключ») игроку вместо ответа.
	 */
	private void sendResponse(String marker, HttpResponse<InputStream> response) throws IOException {
		if (response.statusCode() != 200) {
			String error = new String(response.body().readAllBytes(), StandardCharsets.UTF_8).trim();
			if (error.length() > ERROR_LIMIT) {
				error = error.substring(0, ERROR_LIMIT); // обрываем длинный ответ ошибки, чтобы не засыпать чат
			}
			sendError("Сервер ответил ошибкой (" + response.statusCode() + "): " + error);
			return;
		}
		try (InputStream body = response.body()) {
			streamReply(body, marker);
		}
	}

	/**
	 * Алгоритм «@all»: один запрос модели — системный промпт из {@code summarize.md}
	 * плюс все личности (каждая как отдельное сообщение: имя + её системный промпт).
	 * Текст сообщения-триггера игнорируется: модель кратко описывает всех персонажей.
	 */
	private void respondAll() {
		String problem = configProblem();
		if (problem != null) {
			sendError(problem); // не задан apiUrl/model/apiKey — объясняем игроку, а не падаем с исключением
			return;
		}

		String summary = ModConfig.readSummarize();
		HttpRequest request = HttpRequest.newBuilder(endpoint())
				.timeout(RESPONSE_TIMEOUT)
				.header("Authorization", "Bearer " + config.apiKey)
				.header("Content-Type", "application/json")
				.POST(HttpRequest.BodyPublishers.ofString(allBody(summary), StandardCharsets.UTF_8))
				.build();

		// Чтение стримингового ответа блокирует поток, поэтому выносим его в отдельный поток.
		Thread worker = new Thread(() -> {
			try {
				sendResponse(config.all, http.send(request, HttpResponse.BodyHandlers.ofInputStream()));
			} catch (InterruptedException e) {
				Thread.currentThread().interrupt();
			} catch (ConnectException e) { // сервер выключен или адрес неверный — объясняем игроку прямо, а не общим «не удалось получить ответ»
				sendError(connectProblem(config.apiUrl));
			} catch (IOException | RuntimeException e) { // остальное игрок видит в чате; в лог дублировать не нужно
				sendError("Не удалось получить ответ от " + config.apiUrl);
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
	 * Размышления ({@code delta.reasoning_content}) сразу уходят в {@link ReasoningOverlay#append(String)} —
	 * буфер и отсчёт времени (раз в секунду) живут внутри {@code append()}.
	 * Ответ начинается с префикса «~&lt;маркер&gt; отвечает: » — чтобы в истории было видно,
	 * что это ответ нейросети, а не сообщения игрока.
	 */
	private void streamReply(InputStream body, String marker) {
		StringBuilder reply = new StringBuilder();
		// Префикс ответа нейросети: «~игорь отвечает: » — маркер берётся из запроса.
		reply.append(QwenBridgeClient.REPLY_MARK + marker + " отвечает: ");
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
					overlay.append(delta.get("reasoning_content").getAsString());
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
		} catch (IOException e) { // стрим оборвался посередине ответа — говорим игроку в чат, а не пишем в лог
			sendError("Не удалось прочитать ответ от " + config.apiUrl);
		}
		// Отправляем остаток, не набравший CHAT_LIMIT символов.
		while (sent < reply.length()) {
			sendChat(reply.substring(sent, Math.min(sent + CHAT_LIMIT, reply.length())));
			sent += CHAT_LIMIT;
		}
	}

	/**
	 * Выводит сообщение об ошибке только этому игроку (не через сервер, как {@link #sendChat(String)},
	 * чтобы не светить данные подключения остальным): текст очищается {@link ChatText#sanitize} —
	 * маркеры вырезаются, чтобы системное сообщение не зациклило обработку чата, — делится на
	 * куски по {@value #CHAT_LIMIT} символов и отправляется через {@code player.sendSystemMessage(...)}.
	 */
	private void sendError(String text) {
		client.queueChat(() -> { // вывод в чат — на главном потоке игры (см. QwenBridgeClient#queueChat)
			Minecraft mc = Minecraft.getInstance();
			if (mc.player == null) {
				return;
			}
			String clean = ChatText.sanitize(config, text);
			for (int i = 0; i < clean.length(); i += CHAT_LIMIT) {
				mc.player.sendSystemMessage(Component.literal(clean.substring(i, Math.min(i + CHAT_LIMIT, clean.length()))));
			}
		});
	}

	private void sendChat(String text) {
		client.queueChat(() -> { // вывод в чат — на главном потоке игры (см. QwenBridgeClient#queueChat)
			Minecraft mc = Minecraft.getInstance();
			if (mc.getConnection() == null) {
				return;
			}
			String clean = ChatText.sanitize(config, text);
			// Пакет serverbound/minecraft:chat держит не более CHAT_LIMIT символов в строке
			// (Utf8String, max 256): длинный текст рвём на сообщения, иначе Netty бросает
			// EncoderException «String too big» и кикнет клиента.
			for (int i = 0; i < clean.length(); i += CHAT_LIMIT) {
				mc.getConnection().sendChat(clean.substring(i, Math.min(i + CHAT_LIMIT, clean.length())));
			}
		});
	}
}
