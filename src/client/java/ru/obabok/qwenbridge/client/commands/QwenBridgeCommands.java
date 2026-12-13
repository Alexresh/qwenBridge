package ru.obabok.qwenbridge.client.commands;

import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.suggestion.SuggestionProvider;

import net.fabricmc.fabric.api.client.command.v2.ClientCommandRegistrationCallback;
import net.fabricmc.fabric.api.client.command.v2.ClientCommands;
import net.fabricmc.fabric.api.client.command.v2.FabricClientCommandSource;
import net.minecraft.network.chat.Component;
import ru.obabok.qwenbridge.client.QwenBridgeClient;
import ru.obabok.qwenbridge.client.config.ModConfig;
import ru.obabok.qwenbridge.client.screens.AiScreen;
import ru.obabok.qwenbridge.client.screens.HistoryScreen;

/**
 * Дерево команды {@code /qwenbridge}: ветки {@code reload}, {@code history} (+ {@code clear}),
 * {@code ai add}, {@code ai delete <mention>} и {@code ai edit <mention>}. Состояние мода
 * (конфиг, история, открытие экранов) берётся из {@link QwenBridgeClient}.
 */
public final class QwenBridgeCommands {

	/** Регистрирует команду {@code /qwenbridge} со всеми ветками. */
	public static void register(QwenBridgeClient client) {
		ClientCommandRegistrationCallback.EVENT.register((dispatcher, buildContext) ->
				dispatcher.register(ClientCommands.literal("qwenbridge")
						.then(ClientCommands.literal("reload").executes(ctx -> {
							client.reload(); // перечитывает qwenbridge.json и папку ai_models/ (см. QwenBridgeClient#reload())
							ctx.getSource().sendFeedback(Component.literal("Конфиг qwenbridge перечитан"));
							return 1;
						}))
						// «history» открывает экран истории, «history clear» очищает её.
						.then(ClientCommands.literal("history")
								.executes(ctx -> {
									client.openScreen(new HistoryScreen(client.getHistory())); // открытие — на следующем тике (см. QwenBridgeClient#openScreen)
									return 1;
								})
								.then(ClientCommands.literal("clear").executes(ctx -> {
									client.getHistory().clear();
									ctx.getSource().sendFeedback(Component.literal("История очищена"));
									return 1;
								})))
						// «ai» — управление ИИ-личностями: создание, удаление и правка (конфиг + файлы промптов в ai_models/).
						.then(ClientCommands.literal("ai")
								.then(ClientCommands.literal("add").executes(ctx -> {
									client.openScreen(new AiScreen(client.getConfig(), null)); // новая личность — экран создания
									return 1;
								}))
								// «delete» убирает имя из конфига и сохраняет его; файл промпта остаётся на диске.
								.then(ClientCommands.literal("delete")
										.then(ClientCommands.argument("mention", StringArgumentType.word())
												.suggests(mentionSuggester(client)) // автодополнение по именам личностей из конфига
												.executes(ctx -> {
													String mention = StringArgumentType.getString(ctx, "mention");
													ModConfig config = client.getConfig();
													int idx = indexOfMention(config, mention);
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
												.suggests(mentionSuggester(client)) // автодополнение по именам личностей из конфига
												.executes(ctx -> {
													String mention = StringArgumentType.getString(ctx, "mention");
													if (indexOfMention(client.getConfig(), mention) == -1) {
														ctx.getSource().sendFeedback(Component.literal("Личность «" + mention + "» не найдена"));
														return 0;
													}
													client.openScreen(new AiScreen(client.getConfig(), mention)); // правка существующей — экран редактирования
													return 1;
												})))))
					);
	}

	/** Индекс имени личности в конфиге или {@code -1}, если такой личности нет. */
	private static int indexOfMention(ModConfig config, String mention) {
		for (int i = 0; i < config.mention.length; i++) {
			if (config.mention[i].equals(mention)) {
				return i;
			}
		}
		return -1;
	}

	/** Автодополнение аргумента {@code <mention>} для команд {@code ai delete}/{@code ai edit}: все имена личностей из конфига. */
	private static SuggestionProvider<FabricClientCommandSource> mentionSuggester(QwenBridgeClient client) {
		return (ctx, builder) -> {
			String typed = builder.getRemainingLowerCase(); // что уже набрано после имени аргумента
			for (String mention : client.getConfig().mention) {
				if (mention.toLowerCase().startsWith(typed)) {
					builder.suggest(mention);
				}
			}
			return builder.buildFuture();
		};
	}
}
