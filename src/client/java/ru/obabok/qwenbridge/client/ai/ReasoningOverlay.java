package ru.obabok.qwenbridge.client.ai;

import net.minecraft.client.Minecraft;
import net.minecraft.network.chat.Component;
import ru.obabok.qwenbridge.client.chat.ChatText;
import ru.obabok.qwenbridge.client.config.ModConfig;

/**
 * Вывод размышлений модели ({@code delta.reasoning_content}) в оверлей: текст копится
 * в буфере, а поток-отправитель раз в секунду берёт из него блок не длиннее
 * {@code config.maxOverlayMessageLength} символов и выводит через {@code sendOverlayMessage()}.
 */
public class ReasoningOverlay {
	private ModConfig config;

	/** Накопленные размышления, ожидающие отправки в оверлей (склеиваются внутри {@link #append(String)}). */
	private final StringBuilder buffer = new StringBuilder();
	private final Object lock = new Object();

	/** Поток-отправитель: раз в секунду берёт блок из буфера и выводит в оверлей. */
	private Thread sender;

	public ReasoningOverlay(ModConfig config) {
		this.config = config;
	}

	/** Перечитанный конфиг ({@code /qwenbridge reload}) подставляется сюда. */
	public void setConfig(ModConfig config) {
		this.config = config;
	}

	/**
	 * Кладёт размышления модели в буфер оверлея: текст склеивается в {@link #buffer}
	 * (фрагменты приходят по словам — отдельно каждый не выводятся), а поток-отправитель
	 * ({@link #sendBlocks()}) раз в секунду берёт из буфера блок не длиннее
	 * {@code config.maxOverlayMessageLength} символов и выводит его через
	 * {@code player.sendOverlayMessage()}. Если отправитель не работает — запускается.
	 */
	public void append(String text) {
		synchronized (lock) {
			buffer.append(text);
			if (sender == null || !sender.isAlive()) {
				sender = new Thread(this::sendBlocks, "QwenBridge-Overlay");
				sender.setDaemon(true);
				sender.start();
			}
		}
	}

	/**
	 * Цикл отправителя: раз в секунду берёт из буфера блок не длиннее
	 * {@code config.maxOverlayMessageLength} символов и выводит его в оверлей. Когда
	 * буфер опустеет — поток останавливается; следующий вызов {@link #append(String)}
	 * запускает его заново. Вызывается из фонового потока.
	 */
	private void sendBlocks() {
		int limit = Math.max(1, config.maxOverlayMessageLength);
		while (true) {
			String block;
			synchronized (lock) {
				if (buffer.isEmpty()) {
					return; // буфер пуст — отправитель останавливается
				}
				block = buffer.substring(0, Math.min(limit, buffer.length()));
				buffer.delete(0, block.length());
			}
			Minecraft client = Minecraft.getInstance();
			if (client.player != null) {
				client.player.sendOverlayMessage(Component.literal(ChatText.sanitize(config, block)));
			}
			try {
				Thread.sleep(1000); // следующий блок — через секунду
			} catch (InterruptedException e) {
				return;
			}
		}
	}
}
