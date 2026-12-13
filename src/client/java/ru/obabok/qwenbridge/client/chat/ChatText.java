package ru.obabok.qwenbridge.client.chat;

import ru.obabok.qwenbridge.client.config.ModConfig;

/** Очистка текста перед выводом в чат или оверлей. */
public final class ChatText {

	/**
	 * Убирает управляющие символы (категории CONTROL и FORMAT) — модель иногда
	 * их выдает, а сервер роняет клиента с «Illegal characters in chat».
	 * Также вырезает все маркеры ({@code config.prefix} + {@code config.mention})
	 * независимо от регистра: иначе ответ содержит маркер (например, «@Qwen»),
	 * событие чата снова вызывает {@code respond()} — «отвечает сам себе».
	 */
	public static String sanitize(ModConfig config, String text) {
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
}
