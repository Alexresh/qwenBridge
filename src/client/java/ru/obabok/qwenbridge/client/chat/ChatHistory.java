package ru.obabok.qwenbridge.client.chat;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.List;

/**
 * Хранит в памяти последние {@code limit} сообщений чата.
 */
public class ChatHistory {
	private final Deque<String> messages = new ArrayDeque<>();
	private int limit;

	public void setLimit(int limit) {
		this.limit = Math.max(limit, 0);
		while (messages.size() > this.limit) {
			messages.removeFirst();
		}
	}

	public void add(String message) {
		messages.addLast(message);
		while (messages.size() > limit) {
			messages.removeFirst();
		}
	}

	public List<String> getMessages() {
		return List.copyOf(messages);
	}

	/** Пустая история: сбрасывается при смене мира (вход на сервер / в одиночную игру). */
	public void clear() {
		messages.clear();
	}
}