package io.github.jacksongrow0.grimpumpkin.grim;

import ac.grim.grimac.command.CloudCommandService;
import ac.grim.grimac.platform.api.command.PlayerSelector;
import ac.grim.grimac.platform.api.manager.cloud.CloudPlatformCommandArguments;
import ac.grim.grimac.platform.api.sender.Sender;
import ac.grim.grimac.shaded.incendo.cloud.Command;
import ac.grim.grimac.shaded.incendo.cloud.CommandManager;
import ac.grim.grimac.shaded.incendo.cloud.context.CommandContext;
import ac.grim.grimac.shaded.incendo.cloud.context.CommandInput;
import ac.grim.grimac.shaded.incendo.cloud.exception.ArgumentParseException;
import ac.grim.grimac.shaded.incendo.cloud.exception.CommandExecutionException;
import ac.grim.grimac.shaded.incendo.cloud.exception.InvalidCommandSenderException;
import ac.grim.grimac.shaded.incendo.cloud.exception.NoPermissionException;
import ac.grim.grimac.shaded.incendo.cloud.execution.ExecutionCoordinator;
import ac.grim.grimac.shaded.incendo.cloud.internal.CommandRegistrationHandler;
import ac.grim.grimac.shaded.incendo.cloud.parser.ArgumentParseResult;
import ac.grim.grimac.shaded.incendo.cloud.parser.ArgumentParser;
import ac.grim.grimac.shaded.incendo.cloud.parser.ParserDescriptor;
import ac.grim.grimac.shaded.incendo.cloud.suggestion.BlockingSuggestionProvider;
import ac.grim.grimac.shaded.incendo.cloud.suggestion.Suggestion;
import ac.grim.grimac.shaded.incendo.cloud.suggestion.SuggestionProvider;
import ac.grim.grimac.shaded.kyori.adventure.text.Component;
import ac.grim.grimac.shaded.kyori.adventure.text.format.NamedTextColor;
import ac.grim.grimac.shaded.packetevents.event.PacketListener;
import ac.grim.grimac.shaded.packetevents.event.PacketReceiveEvent;
import ac.grim.grimac.shaded.packetevents.event.PacketSendEvent;
import ac.grim.grimac.shaded.packetevents.protocol.chat.Node;
import ac.grim.grimac.shaded.packetevents.protocol.chat.Parsers;
import ac.grim.grimac.shaded.packetevents.protocol.packettype.PacketType;
import ac.grim.grimac.shaded.packetevents.resources.ResourceLocation;
import ac.grim.grimac.shaded.packetevents.wrapper.play.client.WrapperPlayClientChatCommand;
import ac.grim.grimac.shaded.packetevents.wrapper.play.client.WrapperPlayClientChatCommandUnsigned;
import ac.grim.grimac.shaded.packetevents.wrapper.play.client.WrapperPlayClientTabComplete;
import ac.grim.grimac.shaded.packetevents.wrapper.play.server.WrapperPlayServerDeclareCommands;
import ac.grim.grimac.shaded.packetevents.wrapper.play.server.WrapperPlayServerTabComplete;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Grim's commands ({@code /grim ...}), answered by the relay: Pumpkin never sees them. The relay runs Grim's own cloud
 * commands, intercepts the player's {@code /grim} commands and their tab completion, and adds {@code /grim} to the
 * command tree Pumpkin sends, for players allowed any of it.
 */
final class RelayCommands implements PacketListener {
    private static final Logger LOG = Logger.getLogger("grim-pumpkin");
    private static final ResourceLocation ASK_SERVER = new ResourceLocation("minecraft", "ask_server");

    private final CommandManager<Sender> manager;
    private final Function<GrimSession, Sender> senders;
    private final Supplier<Collection<GrimSession>> online;
    private final Set<String> roots = new HashSet<>();

    RelayCommands(Function<GrimSession, Sender> senders, Supplier<Collection<GrimSession>> online, Executor executor) {
        this.senders = senders;
        this.online = online;
        this.manager = new CommandManager<>(ExecutionCoordinator.coordinatorFor(executor),
                CommandRegistrationHandler.nullCommandRegistrationHandler()) {
            @Override
            public boolean hasPermission(Sender sender, String permission) {
                return permission.isEmpty() || sender.hasPermission(permission);
            }
        };
        var exceptions = manager.exceptionController();
        exceptions.registerHandler(NoPermissionException.class, c -> c.context().sender().sendMessage(
                Component.text("You don't have permission to do that.", NamedTextColor.RED)));
        exceptions.registerHandler(InvalidCommandSenderException.class, c -> c.context().sender().sendMessage(
                Component.text(c.exception().getMessage(), NamedTextColor.RED)));
        exceptions.registerHandler(ArgumentParseException.class, c -> c.context().sender().sendMessage(
                Component.text("Invalid argument: " + c.exception().getCause().getMessage(), NamedTextColor.RED)));
        exceptions.registerHandler(CommandExecutionException.class, c -> {
            LOG.log(Level.SEVERE, "A Grim command failed", c.exception().getCause());
            c.context().sender().sendMessage(Component.text("The command failed; see the relay's log.", NamedTextColor.RED));
        });
    }

    /** Registers Grim's commands; call once Grim has started. */
    void register() {
        new CloudCommandService(() -> manager, arguments).registerCommands();
        for (Command<Sender> command : manager.commands()) {
            roots.add(command.rootComponent().name().toLowerCase(Locale.ROOT));
            command.rootComponent().alternativeAliases().forEach(alias -> roots.add(alias.toLowerCase(Locale.ROOT)));
        }
        LOG.info("Grim's commands: /" + String.join(", /", roots));
    }

    /** Whether {@code line} (without the slash) is one of Grim's commands. */
    boolean isGrimCommand(String line) {
        String root = line.strip();
        int space = root.indexOf(' ');
        if (space >= 0) root = root.substring(0, space);
        return roots.contains(root.toLowerCase(Locale.ROOT));
    }

    CompletableFuture<?> execute(Sender sender, String line) {
        return manager.commandExecutor().executeCommand(sender, line.strip());
    }

    private boolean mayUseAny(Sender sender) {
        for (Command<Sender> command : manager.commands()) {
            if (manager.testPermission(sender, command.commandPermission()).allowed()) return true;
        }
        return false;
    }

    // ---- Packets -----------------------------------------------------------------------------------------------

    @Override
    public void onPacketReceive(PacketReceiveEvent event) {
        if (event.isCancelled()) return;
        String line;
        if (event.getPacketType() == PacketType.Play.Client.CHAT_COMMAND_UNSIGNED) {
            line = new WrapperPlayClientChatCommandUnsigned(event).getCommand();
        } else if (event.getPacketType() == PacketType.Play.Client.CHAT_COMMAND) {
            line = new WrapperPlayClientChatCommand(event).getCommand();
        } else if (event.getPacketType() == PacketType.Play.Client.TAB_COMPLETE) {
            complete(event);
            return;
        } else {
            return;
        }
        if (!isGrimCommand(line)) return;
        GrimSession session = GrimSession.of(event.getChannel());
        if (session == null) return;
        event.setCancelled(true);
        execute(senders.apply(session), line);
    }

    private void complete(PacketReceiveEvent event) {
        WrapperPlayClientTabComplete request = new WrapperPlayClientTabComplete(event);
        String text = request.getText();
        if (!text.startsWith("/") || !isGrimCommand(text.substring(1)) || text.indexOf(' ') < 0) return;
        GrimSession session = GrimSession.of(event.getChannel());
        if (session == null) return;
        event.setCancelled(true);
        int begin = text.lastIndexOf(' ') + 1;
        Integer transaction = request.getTransactionId().orElse(0);
        manager.suggestionFactory().suggest(senders.apply(session), text.substring(1)).thenAccept(suggestions -> {
            List<WrapperPlayServerTabComplete.CommandMatch> matches = new ArrayList<>();
            for (Suggestion suggestion : suggestions.list()) {
                String match = suggestion.suggestion();
                int space = match.lastIndexOf(' ');
                matches.add(new WrapperPlayServerTabComplete.CommandMatch(space >= 0 ? match.substring(space + 1) : match));
            }
            session.user.sendPacket(new WrapperPlayServerTabComplete(transaction,
                    new WrapperPlayServerTabComplete.CommandRange(begin, text.length()), matches));
        });
    }

    @Override
    public void onPacketSend(PacketSendEvent event) {
        if (event.isCancelled() || event.getPacketType() != PacketType.Play.Server.DECLARE_COMMANDS) return;
        GrimSession session = GrimSession.of(event.getChannel());
        if (session == null || !mayUseAny(senders.apply(session))) return;
        WrapperPlayServerDeclareCommands tree = new WrapperPlayServerDeclareCommands(event);
        List<Node> nodes = new ArrayList<>(tree.getNodes());
        Node root = nodes.get(tree.getRootIndex());
        List<Integer> rootChildren = new ArrayList<>(root.getChildren());
        int args = nodes.size();
        // The rest of the line, completed by asking the server (here, the relay). Not BRIGADIER_STRING: 26.4 has no such
        // type, so it would be sent as -1, and ViaBackwards disconnects older clients over it.
        nodes.add(new Node((byte) (0x02 | 0x04 | 0x10), List.of(), 0, "args", Parsers.GREEDY_STRING, List.of(), ASK_SERVER));
        for (String name : roots) {
            rootChildren.add(nodes.size());
            nodes.add(new Node((byte) (0x01 | 0x04), List.of(args), 0, name, (Parsers.Parser) null, null, null));
        }
        root.setChildren(rootChildren);
        tree.setNodes(nodes);
        event.markForReEncode(true);
    }

    // ---- Player arguments --------------------------------------------------------------------------------------

    private final CloudPlatformCommandArguments arguments = new CloudPlatformCommandArguments() {
        @Override
        public ParserDescriptor<Sender, PlayerSelector> singlePlayerSelectorParser() {
            return ParserDescriptor.of(new PlayerParser(), PlayerSelector.class);
        }

        @Override
        public SuggestionProvider<Sender> onlinePlayerSuggestions() {
            return (context, input) -> CompletableFuture.completedFuture(
                    online.get().stream().map(s -> Suggestion.suggestion(s.name())).toList());
        }
    };

    /** A player online through this relay, by name (or {@code @s}: the sender). */
    private final class PlayerParser implements ArgumentParser<Sender, PlayerSelector>, BlockingSuggestionProvider.Strings<Sender> {
        @Override
        public ArgumentParseResult<PlayerSelector> parse(CommandContext<Sender> context, CommandInput input) {
            String token = input.readString();
            Sender found = null;
            if (token.equals("@s") && context.sender().isPlayer()) {
                found = context.sender();
            } else {
                for (GrimSession session : online.get()) {
                    if (token.equalsIgnoreCase(session.name())) found = senders.apply(session);
                }
            }
            if (found == null) return ArgumentParseResult.failure(new IllegalArgumentException("No player online named " + token));
            Sender player = found;
            return ArgumentParseResult.success(new PlayerSelector() {
                @Override public boolean isSingle() { return true; }
                @Override public Sender getSinglePlayer() { return player; }
                @Override public Collection<Sender> getPlayers() { return List.of(player); }
                @Override public String inputString() { return token; }
            });
        }

        @Override
        public Iterable<String> stringSuggestions(CommandContext<Sender> context, CommandInput input) {
            return online.get().stream().map(GrimSession::name).toList();
        }
    }
}
