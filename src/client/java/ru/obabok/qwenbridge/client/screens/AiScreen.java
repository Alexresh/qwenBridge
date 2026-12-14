package ru.obabok.qwenbridge.client.screens;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;

import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.components.MultiLineEditBox;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;
import ru.obabok.qwenbridge.client.QwenBridgeClient;
import ru.obabok.qwenbridge.client.config.ModConfig;

/**
 * Экран создания/редактирования ИИ-личности: поле «Mention», большой текстбокс для ввода
 * системного промпта и кнопки «Создать»/«Сохранить» и «Отмена». Открывается командами
 * {@code /qwenbridge ai add} (новая личность) или {@code /qwenbridge ai edit <mention>}
 * (правка существующей: имя и текущий промпт уже заполнены). Кнопка создания/сохранения
 * добавляет в конфиг новый mention ({@link ModConfig#save()} пишет {@code qwenbridge.json})
 * и создаёт файл {@code ai_models/<mention>.md} с текстом промпта; при переименовании старый
 * файл удаляется. «Отмена» закрывает экран без сохранения.
 */
public class AiScreen extends Screen {

	/** Отступ текста от краёв экрана (пикселей), как в {@link HistoryScreen}. */
	private static final int MARGIN = 10;

	/** Ширина поля «Mention» (пикселей). */
	private static final int MENTION_BOX_WIDTH = 200;

	/** Максимальная ширина большого текстбокса системного промпта (пикселей). */
	private static final int MAX_PROMPT_BOX_WIDTH = 640;

	/** Максимальная высота большого текстбокса системного промпта (пикселей), чтобы он не занимал весь экран. */
	private static final int MAX_PROMPT_BOX_HEIGHT = 320;

	/** Отступ между кнопками «Создать»/«Сохранить» и «Отмена» (пикселей). */
	private static final int BUTTON_GAP = 8;

	/** Конфиг, который меняет экран: добавление/замена mention и {@code save()}. */
	private final ModConfig config;

	/** Редактируемая личность ({@code ai edit <mention>}); {@code null} — создание новой. */
	private final String originalMention;

	private EditBox mentionBox;
	private MultiLineEditBox promptBox;

	public AiScreen(ModConfig config, String originalMention) {
		super(Component.literal(originalMention == null ? "Создание ИИ" : "Редактирование ИИ"));
		this.config = config;
		this.originalMention = originalMention;
	}

	@Override
	protected void init() {
		int centerX = width / 2;

		// Поле «Mention»: имя личности без префикса (например, {@code @qwen}).
		// Подпись «Mention» рисуется над полем в extractRenderState().
		int mentionBoxY = MARGIN + font.lineHeight * 2 + 8; // под заголовком и подписью
		mentionBox = new EditBox(font, centerX - MENTION_BOX_WIDTH / 2, mentionBoxY,
				MENTION_BOX_WIDTH, Button.DEFAULT_HEIGHT, Component.literal("например qwen"));
		addRenderableWidget(mentionBox);

		if (originalMention != null) {
			// Правка существующей: имя уже заполнено.
			mentionBox.setValue(originalMention);
		}

		// Большой текстбокс системного промпта: занимает почти всю ширину экрана,
		// высота — сколько влезает между подписью и кнопками (не больше {@value #MAX_PROMPT_BOX_HEIGHT}).
		int promptWidth = Math.min(width - 4 * MARGIN, MAX_PROMPT_BOX_WIDTH);
		int promptBoxY = mentionBoxY + Button.DEFAULT_HEIGHT + font.lineHeight + 8; // подпись «Системный промпт» — между полем и текстбоксом (рисуется в extractRenderState)
		int buttonsY = height - Button.DEFAULT_HEIGHT - MARGIN; // ряд кнопок внизу экрана
		int promptHeight = Math.max(80, Math.min(buttonsY - promptBoxY - 10, MAX_PROMPT_BOX_HEIGHT));
		promptBox = MultiLineEditBox.builder()
				.setX(centerX - promptWidth / 2)
				.setY(promptBoxY)
				.setPlaceholder(Component.literal("Системный промпт личности..."))
				.build(font, promptWidth, promptHeight, Component.literal("Системный промпт личности..."));
		addRenderableWidget(promptBox);

		if (originalMention != null) {
			String prompt = ModConfig.readPrompt(originalMention);
			promptBox.setValue(prompt == null ? "" : prompt); // файла промпта нет — пустой текстбокс
		}

		// Кнопки «Создать»/«Сохранить» и «Отмена» — по центру снизу, с отступом {@value #BUTTON_GAP} пикселей между ними.
		String saveLabel = originalMention == null ? "Создать" : "Сохранить";
		addRenderableWidget(Button.builder(Component.literal(saveLabel), button -> save())
				.bounds(centerX - Button.DEFAULT_WIDTH - BUTTON_GAP / 2, buttonsY,
						Button.DEFAULT_WIDTH, Button.DEFAULT_HEIGHT).build());
		addRenderableWidget(Button.builder(Component.literal("Отмена"), button -> Minecraft.getInstance().gui.setScreen(null))
				.bounds(centerX + BUTTON_GAP / 2, buttonsY,
						Button.DEFAULT_WIDTH, Button.DEFAULT_HEIGHT).build());
	}

	@Override
	public void extractRenderState(GuiGraphicsExtractor graphics, int mouseX, int mouseY, float partialTick) {
		super.extractRenderState(graphics, mouseX, mouseY, partialTick); // кнопки и текстбоксы (виджеты)
		graphics.centeredText(font, getTitle(), width / 2, MARGIN, 0xFFFFFFFF);

		// Подписи над полями ввода.
		graphics.text(font, Component.literal("Mention"),
				mentionBox.getX(), mentionBox.getY() - font.lineHeight - 4, 0xFFE0E0E0);
		graphics.text(font, Component.literal("Системный промпт"),
				promptBox.getX(), promptBox.getY() - font.lineHeight - 4, 0xFFE0E0E0);
	}

	@Override
	protected void setInitialFocus() {
		// Создание — фокус на поле «Mention»; правка — на текстбокс промпта (имя уже заполнено).
		setFocused(originalMention == null ? mentionBox : promptBox);
	}

	/**
	 * Кнопка «Создать»/«Сохранить»: проверить имя, записать файл промпта и конфиг,
	 * отчитаться в чат и закрыть экран. При неудаче (пустое имя, повтор, ошибка записи)
	 * экран остаётся открытым — пользователь может исправить данные.
	 */
	private void save() {
		String mention = mentionBox.getValue().trim();
		if (mention.isEmpty()) {
			sendFeedback("Укажите имя личности");
			return;
		}

		// Имя не должно повторяться среди остальных личностей (без учёта регистра, как маркеры в чате).
		for (String existing : config.mention) {
			boolean isOriginal = originalMention != null && existing.equalsIgnoreCase(originalMention);
			if (!isOriginal && existing.equalsIgnoreCase(mention)) {
				sendFeedback("Личность «" + mention + "» уже существует");
				return; // экран остаётся открытым — выберите другое имя
			}
		}

		// Сначала пишем файл промпта: если не получилось, конфиг остаётся нетронутым.
		Path promptFile = ModConfig.promptFile(mention); // ai_models/<mention>.md
		try {
			Files.writeString(promptFile, promptBox.getValue());
			if (originalMention != null && !originalMention.equals(mention)) {
				Files.deleteIfExists(ModConfig.promptFile(originalMention)); // переименование: старый файл уже не нужен
			}
		} catch (IOException e) {
			QwenBridgeClient.LOGGER.warn("Не удалось записать {}", promptFile, e);
			sendFeedback("Не удалось записать файл промпта");
			return; // экран остаётся открытым — можно повторить
		}

		if (originalMention == null) {
			// Новая личность: добавить имя в конфиг.
			String[] extended = Arrays.copyOf(config.mention, config.mention.length + 1);
			extended[config.mention.length] = mention;
			config.mention = extended;
		} else {
			for (int i = 0; i < config.mention.length; i++) {
				if (config.mention[i].equals(originalMention)) {
					config.mention[i] = mention; // переименование: запись в конфиге меняется на новую
					break;
				}
			}
		}
		config.save(); // qwenbridge.json записан

		sendFeedback(originalMention == null ? "Личность «" + mention + "» создана" : "Изменения сохранены");
		Minecraft.getInstance().gui.setScreen(null); // закрыть экран
	}

	/** Отправляет короткое сообщение в чат: подтверждение создания/сохранения или ошибку. */
	private void sendFeedback(String text) {
		Minecraft client = Minecraft.getInstance();
		if (client.getConnection() != null) {
			client.getConnection().sendChat(text);
		}
	}
}
