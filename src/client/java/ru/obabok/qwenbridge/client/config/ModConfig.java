package ru.obabok.qwenbridge.client.config;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import net.fabricmc.loader.api.FabricLoader;
import ru.obabok.qwenbridge.client.QwenBridgeClient;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * Конфиг мода, хранится в папке {@code config/qwenbridge/}.
 */
public class ModConfig {
	/** Сколько последних сообщений чата держать в памяти. */
	public int historySize = 20;

	/** Префикс маркера обращения (по умолчанию {@code @}, как в {@code @qwen}). */
	public String prefix = "@";

	/** Маркеры, по которым сообщение считается адресованным клиенту (без префикса). */
	public String[] mention = { "qwen" };

	/** Маркер «спросить всех»: при {@code prefix + all} все личности уходят одним запросом (имя + промпт каждой), и ответ кратко описывает каждого персонажа. */
	public String all = "all";

	/** Базовый адрес сервера llama.cpp (OpenAI-совместимый API). Задай в {@code config/qwenbridge/qwenbridge.json}. */
	public String apiUrl = "";

	/** API-ключ, передаваемый в заголовке Authorization. */
	public String apiKey = "";

	/** Имя модели на сервере. */
	public String model = "";

	/** Максимальная длина ответа модели в токенах (ограничение «не отвечать длинно»). */
	public int maxTokens = 1024;

	/** Температура сэмплирования в запросе к серверу. */
	public double temperature = 0.6;

	/**
	 * Думают ли личности перед ответом: {@code "off"} — не думать, {@code "low"} —
	 * кратко обдумывать (иное значение уходит в {@code reasoning_effort}, например «medium»).
	 * Размышления в чат не попадают — только финальный ответ.
	 */
	public String thinking = "off";

	/**
	 * Максимальная длина блока размышлений в оверлее (символов): раздумья модели
	 * копятся в буфере и выводятся через {@code sendOverlayMessage()} блоками
	 * не длиннее этого значения.
	 */
	public int maxOverlayMessageLength = 50;

	private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();

	/** Папка конфига мода: {@code config/qwenbridge/}. */
	public static Path configDir() {
		return FabricLoader.getInstance().getConfigDir().resolve("qwenbridge");
	}

	public static Path configFile() {
		return configDir().resolve("qwenbridge.json");
	}

	/** Папка системных промптов: {@code config/qwenbridge/ai_models/}. */
	public static Path aiModelsDir() {
		return configDir().resolve("ai_models");
	}

	/** Файл системного промпта для маркера: {@code ai_models/<mention>.md} (имя без префикса). */
	public static Path promptFile(String mention) {
		return aiModelsDir().resolve(mention + ".md");
	}

	/** Файл промпта суммаризатора: {@code ai_models/summarize.md}. */
	public static Path summarizeFile() {
		return aiModelsDir().resolve("summarize.md");
	}

	/**
	 * Читает конфиг с диска; если файла нет — создаёт его со значениями по умолчанию.
	 * Затем проверяет папку {@code ai_models/}: для каждого маркера, у которого
	 * файла промпта нет, создаётся пустой файл с именем маркера.
	 */
	public static ModConfig load() {
		Path file = configFile();
		ModConfig config = new ModConfig();

		if (Files.exists(file)) {
			try {
				ModConfig parsed = GSON.fromJson(Files.newBufferedReader(file), ModConfig.class);
				if (parsed != null) {
					config = parsed;
				}
			} catch (IOException | RuntimeException e) {
				QwenBridgeClient.LOGGER.warn("Не удалось прочитать {}, использую значения по умолчанию", file, e);
			}
		} else {
			config.save();
		}

		ensurePromptFiles(config);
		return config;
	}

	/** Для каждого маркера создаёт пустой файл промпта в {@code ai_models/}, если файла ещё нет. */
	private static void ensurePromptFiles(ModConfig config) {
		Path dir = aiModelsDir();
		try {
			Files.createDirectories(dir);
		} catch (IOException e) {
			QwenBridgeClient.LOGGER.warn("Не удалось создать {}", dir, e);
			return;
		}
		for (String mention : config.mention) {
			Path file = promptFile(mention);
			if (!Files.exists(file)) {
				try {
					Files.createFile(file);
				} catch (IOException e) {
					QwenBridgeClient.LOGGER.warn("Не удалось создать {}", file, e);
				}
			}
		}
	}

	/**
	 * Читает системный промпт маркера из {@code ai_models/<mention>.md};
	 * если файла нет — {@code null} (запрос уходит без системного промпта).
	 */
	public static String readPrompt(String mention) {
		return readFile(promptFile(mention));
	}

	/** Читает промпт суммаризатора из {@code ai_models/summarize.md}; если файла нет — {@code null}. */
	public static String readSummarize() {
		return readFile(summarizeFile());
	}

	private static String readFile(Path file) {
		if (!Files.exists(file)) {
			return null;
		}
		try {
			return Files.readString(file);
		} catch (IOException e) {
			QwenBridgeClient.LOGGER.warn("Не удалось прочитать {}", file, e);
			return null;
		}
	}

	public void save() {
		Path file = configFile();
		try {
			Files.createDirectories(file.getParent());
			Files.writeString(file, GSON.toJson(this));
		} catch (IOException e) {
			QwenBridgeClient.LOGGER.warn("Не удалось записать {}", file, e);
		}
	}
}