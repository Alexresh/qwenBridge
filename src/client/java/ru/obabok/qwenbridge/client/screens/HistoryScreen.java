package ru.obabok.qwenbridge.client.screens;

import java.util.List;

import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;
import ru.obabok.qwenbridge.client.chat.ChatHistory;

/**
 * Экран истории чата: показывает все сообщения, которые модель видит как контекст,
 * и кнопкой «Очистить историю» сбрасывает историю. Открывается командой
 * {@code /qwenbridge history}.
 */
public class HistoryScreen extends Screen {

	/** Отступ текста от левого края экрана (символов/пикселей). */
	private static final int MARGIN = 10;

	private final ChatHistory history;

	public HistoryScreen(ChatHistory history) {
		super(Component.literal("История"));
		this.history = history;
	}

	@Override
	protected void init() {
		int buttonWidth = Button.DEFAULT_WIDTH;
		int buttonHeight = Button.DEFAULT_HEIGHT;
		addRenderableWidget(Button.builder(Component.literal("Очистить историю"), button -> history.clear())
				.bounds((width - buttonWidth) / 2, height - buttonHeight - MARGIN, buttonWidth, buttonHeight)
				.build());
	}

	@Override
	public void extractRenderState(GuiGraphicsExtractor graphics, int mouseX, int mouseY, float partialTick) {
		super.extractRenderState(graphics, mouseX, mouseY, partialTick); // кнопки (виджеты)
		graphics.centeredText(font, getTitle(), width / 2, MARGIN, 0xFFFFFFFF);

		List<String> messages = history.getMessages();
		if (messages.isEmpty()) {
			graphics.centeredText(font, Component.literal("История пуста"), width / 2, height / 2, 0xFFA0A0A0);
			return;
		}

		int y = MARGIN + font.lineHeight + 4; // под заголовком
		for (String message : messages) {
			if (y > height - Button.DEFAULT_HEIGHT - 2 * MARGIN) {
				break; // сообщений больше, чем влезает на экран — не рисуем за кнопкой
			}
			// Длинные строки обрезаем по ширине экрана, чтобы текст не выходил за границы.
			String line = font.plainSubstrByWidth(message, width - 2 * MARGIN);
			graphics.text(font, line, MARGIN, y, 0xFFE0E0E0);
			y += font.lineHeight;
		}
	}
}