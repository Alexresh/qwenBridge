package ru.obabok.qwenbridge.client;

import java.util.concurrent.ConcurrentLinkedQueue;

import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.message.v1.ClientReceiveMessageEvents;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayConnectionEvents;
import net.minecraft.client.gui.screens.Screen;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import ru.obabok.qwenbridge.client.ai.AiResponder;
import ru.obabok.qwenbridge.client.ai.ReasoningOverlay;
import ru.obabok.qwenbridge.client.chat.ChatHistory;
import ru.obabok.qwenbridge.client.commands.QwenBridgeCommands;
import ru.obabok.qwenbridge.client.config.ModConfig;

/**
 * Клиентский entrypoint: загружает конфиг, подписывается на события чата и входа в мир
 * и регистрирует команду {@code /qwenbridge} ({@link QwenBridgeCommands}). Запросы модели
 * и стриминг ответов — в {@link AiResponder}, размышления — в {@link ReasoningOverlay}.
 */
public class QwenBridgeClient implements ClientModInitializer {

	/** Идентификатор мода ({@code fabric.mod.json}); используется для логгера. */
	public static final String MOD_ID = "qwenbridge";

	/** Логгер мода: имя берётся из {@link #MOD_ID}, чтобы в логе было видно, кто писал запись. */
	public static final Logger LOGGER = LoggerFactory.getLogger(MOD_ID);

	/**
	 * Префикс ответа нейросети в чате: «~&lt;маркер&gt; отвечает: ». Модель видит в истории
	 * свои ответы под этим префиксом и отличает их от сообщений игрока (ник слева).
	 */
	public static final String REPLY_MARK = "~";

	private ModConfig config;
	private final ChatHistory history = new ChatHistory();
	private ReasoningOverlay overlay;
	private AiResponder responder;

	/**
	 * Экран, который открыть на следующем тике вместо {@code executes()} команды: чат, из которого
	 * выполнена команда, закрывается сам после её выполнения ({@code ChatScreen} вызывает
	 * {@code setScreen(null)}), и открытый прямо из команды экран тут же затирается. Поэтому
	 * открытие откладываем до {@code END_CLIENT_TICK}. Команды: {@code history}, {@code ai add},
	 * {@code ai edit <mention>}.
	 */
	private Screen pendingScreen;

	/**
	 * Очередь задач для главного потока игры: фоновые потоки ({@code QwenBridge-HTTP}) пишут сюда вывод в чат, а {@code END_CLIENT_TICK} выполняет их на главном потоке — прямой вызов {@code sendSystemMessage()} из фонового потока кидает «Rendersystem called from wrong thread» при bake глифа шрифта ({@code RenderSystem.assertOnRenderThread}).
	 */
	private final ConcurrentLinkedQueue<Runnable> pendingChat = new ConcurrentLinkedQueue<>();

	/** Ставит задачу на выполнение в главном потоке игры: задачи выполнятся на ближайшем {@code END_CLIENT_TICK} (см. {@link #pendingChat}). */
	public void queueChat(Runnable task) {
		pendingChat.add(task);
	}

	@Override
	public void onInitializeClient() {
		config = ModConfig.load();
		history.setLimit(config.historySize);
		overlay = new ReasoningOverlay(config);
		responder = new AiResponder(this, config, history, overlay);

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
			Runnable task; // вывод в чат из фоновых потоков — на главном (см. #queueChat)
			while ((task = pendingChat.poll()) != null) {
				task.run();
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
				responder.respond(text, marker);
			}
		});

		// Системные сообщения сервера (не сообщения игроков) — тоже в историю.
		ClientReceiveMessageEvents.GAME.register((message, isOverlay) -> {
			if(isOverlay) return;
			String text = message.getString();
			history.add(text);
			String marker = matchedMarker(text);
			if (marker != null) {
				responder.respond(text, marker);
			}
		});

		// Команды /qwenbridge reload | history | history clear | ai add | ai delete <mention> | ai edit <mention>.
		QwenBridgeCommands.register(this);
	}

	/** Перечитывает {@code qwenbridge.json} и папку {@code ai_models/}; новый конфиг получают все компоненты. */
	public void reload() {
		config = ModConfig.load();
		history.setLimit(config.historySize);
		responder.setConfig(config);
		overlay.setConfig(config);
	}

	/** Открывает экран на следующем тике вместо {@code executes()} команды (см. поле {@link #pendingScreen}). */
	public void openScreen(Screen screen) {
		pendingScreen = screen;
	}

	/** Текущий конфиг мода ({@code /qwenbridge reload} подменяет его целиком). */
	public ModConfig getConfig() {
		return config;
	}

	public ChatHistory getHistory() {
		return history;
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
}
