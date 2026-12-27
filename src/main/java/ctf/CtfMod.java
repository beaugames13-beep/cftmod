package ctf;

import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.mojang.brigadier.context.CommandContext;
import com.mojang.brigadier.exceptions.CommandSyntaxException;
import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.fabricmc.fabric.api.networking.v1.ServerPlayConnectionEvents;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.commands.arguments.coordinates.BlockPosArgument;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
import net.minecraft.core.Registry;
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.NbtIo;
import net.minecraft.nbt.NbtOps;
import net.minecraft.nbt.Tag;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.component.CustomData;
import net.minecraft.world.item.component.DyedItemColor;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockBehaviour;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.storage.LevelResource;

import java.io.IOException;
import java.io.Reader;
import java.io.Writer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;

public class CtfMod implements ModInitializer {
    static final class Flag {
        final String id, color;
        final int rgb;
        BlockPos pos;
        String dim;
        String carrier;
        int score;
        Flag(String id, String color, int rgb) { this.id = id; this.color = color; this.rgb = rgb; }
        String name() { return id.toUpperCase(Locale.ROOT); }
    }

    private final Flag red = new Flag("red", "red", 16733525);
    private final Flag blue = new Flag("blue", "blue", 5592575);
    private final Map<String, Flag> teams = new HashMap<>();
    private final Map<String, Integer> captures = new HashMap<>();
    private MinecraftServer server;
    private static final EquipmentSlot[] ARMOUR = {EquipmentSlot.HEAD, EquipmentSlot.CHEST, EquipmentSlot.LEGS, EquipmentSlot.FEET};
    private Block chooser;
    private boolean picked;
    private CompoundTag saved = new CompoundTag();
    private int clock20;
    private boolean running;
    private int duration = 600 * 20;
    private int left;

    @Override
    public void onInitialize() {
        registerChooser();
        ServerLifecycleEvents.SERVER_STARTED.register(s -> { server = s; load(); loadArmour(); });
        ServerLifecycleEvents.SERVER_STOPPING.register(s -> { if (running || !teams.isEmpty()) end(); });
        ServerTickEvents.END_SERVER_TICK.register(s -> {
            if (++clock20 % 20 == 0) syncArmour();
            if (running) tick();
        });
        ServerPlayConnectionEvents.JOIN.register((handler, sender, s) -> {
            if (!running) s.execute(() -> run("attribute " + handler.player.getScoreboardName()
                    + " minecraft:waypoint_transmit_range base reset"));
        });

        CommandRegistrationCallback.EVENT.register((d, access, env) -> {
            for (Flag f : List.of(red, blue)) {
                d.register(Commands.literal("set").requires(Commands.hasPermission(Commands.LEVEL_GAMEMASTERS))
                        .then(Commands.literal(f.id)
                                .then(Commands.literal("flag")
                                        .executes(c -> setFlag(c, f, c.getSource().getPlayerOrException().blockPosition().below()))
                                        .then(Commands.argument("pos", BlockPosArgument.blockPos())
                                                .executes(c -> setFlag(c, f, BlockPosArgument.getBlockPos(c, "pos")))))));
                d.register(Commands.literal("join")
                        .then(Commands.literal(f.id).executes(c -> {
                            ServerPlayer p = c.getSource().getPlayerOrException();
                            if (f.carrier == null && other(f).carrier == null) {
                                join(p.getScoreboardName(), f);
                                return say(c, "You joined " + f.name());
                            }
                            return fail(c, "Wait until no flag is being carried");
                        })));
            }
            d.register(Commands.literal("split").requires(Commands.hasPermission(Commands.LEVEL_GAMEMASTERS))
                    .then(Commands.literal("teams").executes(this::split)));
            d.register(Commands.literal("team").requires(Commands.hasPermission(Commands.LEVEL_GAMEMASTERS))
                    .then(Commands.literal("split").executes(this::split)));
            d.register(Commands.literal("start").requires(Commands.hasPermission(Commands.LEVEL_GAMEMASTERS))
                    .then(Commands.literal("event").executes(this::start)));
            d.register(Commands.literal("end").requires(Commands.hasPermission(Commands.LEVEL_GAMEMASTERS))
                    .then(Commands.literal("event").executes(c -> {
                        if (!running && teams.isEmpty()) return fail(c, "No event or teams to end");
                        end();
                        return 1;
                    })));
            var set = Commands.literal("set");
            var amount = Commands.argument("amount", IntegerArgumentType.integer(1, 100000));
            for (var unit : Map.of("seconds", 1, "minutes", 60, "hours", 3600).entrySet()) {
                amount.then(Commands.literal(unit.getKey()).executes(c -> {
                    long ticks = (long) IntegerArgumentType.getInteger(c, "amount") * unit.getValue() * 20L;
                    duration = (int) Math.min(ticks, 24L * 3600 * 20);
                    if (running) {
                        left = duration;
                        run("bossbar set ctf:timer max " + duration);
                        run("bossbar set ctf:top max " + duration);
                        run("bossbar set ctf:players max " + duration);
                        hud();
                    }
                    save();
                    return say(c, "Timer set to " + clock(duration));
                }));
            }
            d.register(Commands.literal("capture").requires(Commands.hasPermission(Commands.LEVEL_GAMEMASTERS))
                    .then(Commands.literal("flag")
                            .then(Commands.literal("timer").then(set.then(amount)))));
        });
    }

    private int say(CommandContext<CommandSourceStack> c, String text) {
        c.getSource().sendSuccess(() -> Component.literal(text), false);
        return 1;
    }

    private int fail(CommandContext<CommandSourceStack> c, String text) {
        c.getSource().sendFailure(Component.literal(text));
        return 0;
    }

    private Flag other(Flag f) { return f == red ? blue : red; }

    private void run(String command) {
        server.getCommands().performPrefixedCommand(
                server.createCommandSourceStack().withSuppressedOutput(), command);
    }

    private void runIn(String dim, String command) { run("execute in " + dim + " run " + command); }

    private int setFlag(CommandContext<CommandSourceStack> c, Flag f, BlockPos pos) throws CommandSyntaxException {
        if (running) return fail(c, "End the event before moving flags");
        if (f.pos != null) runIn(f.dim, "forceload remove " + f.pos.getX() + " " + f.pos.getZ());
        run("kill @e[tag=ctf_" + f.id + "]");
        f.pos = pos.immutable();
        f.dim = c.getSource().getLevel().dimension().identifier().toString();
        Flag o = other(f);
        if (o.pos != null) runIn(o.dim, "forceload add " + o.pos.getX() + " " + o.pos.getZ());
        place(f);
        save();
        return say(c, f.name() + " flag set at " + pos.getX() + " " + pos.getY() + " " + pos.getZ());
    }

    private void place(Flag f) {
        int x = f.pos.getX(), y = f.pos.getY(), z = f.pos.getZ();
        f.carrier = null;
        runIn(f.dim, "forceload add " + x + " " + z);
        run("kill @e[tag=ctf_" + f.id + "]");
        String tags = "Tags:[\"ctf_" + f.id + "\",\"ctf_" + f.id;
        runIn(f.dim, "summon minecraft:block_display " + x + " " + y + " " + z
                + " {block_state:{Name:\"minecraft:" + f.color + "_stained_glass\"},Glowing:1b,glow_color_override:" + f.rgb
                + ",transformation:{left_rotation:[0f,0f,0f,1f],right_rotation:[0f,0f,0f,1f],"
                + "translation:[-0.005f,-0.005f,-0.005f],scale:[1.01f,1.01f,1.01f]}," + tags + "_block\"]}");
        runIn(f.dim, "summon minecraft:item_display " + (x + 0.5) + " " + (y + 2.0) + " " + (z + 0.5)
                + " {item:{id:\"minecraft:" + f.color + "_banner\",count:1},teleport_duration:2," + tags + "_flag\"]}");
        runIn(f.dim, "summon minecraft:armor_stand " + (x + 0.5) + " " + (y + 1.0) + " " + (z + 0.5)
                + " {Invisible:1b,Marker:1b,NoGravity:1b,attributes:[{id:\"minecraft:waypoint_transmit_range\",base:60000000.0d}],"
                + tags + "_wp\"]}");
        runIn(f.dim, "waypoint modify @e[type=minecraft:armor_stand,tag=ctf_" + f.id + "_wp,limit=1] color " + f.color);
    }

    private void move(Flag f, double x, double y, double z) {
        runIn(f.dim, String.format(Locale.ROOT, "tp @e[tag=ctf_%s_flag] %.2f %.2f %.2f", f.id, x, y + 3.0, z));
        runIn(f.dim, String.format(Locale.ROOT, "tp @e[tag=ctf_%s_wp] %.2f %.2f %.2f", f.id, x, y + 1.0, z));
    }

    private void sendHome(Flag f) {
        if (f.carrier != null) {
            run("effect clear " + f.carrier + " minecraft:glowing");
            run("effect clear " + f.carrier + " minecraft:slowness");
        }
        f.carrier = null;
        double x = f.pos.getX() + 0.5, z = f.pos.getZ() + 0.5;
        int y = f.pos.getY();
        runIn(f.dim, String.format(Locale.ROOT, "tp @e[tag=ctf_%s_flag] %.2f %.2f %.2f", f.id, x, y + 2.0, z));
        runIn(f.dim, String.format(Locale.ROOT, "tp @e[tag=ctf_%s_wp] %.2f %.2f %.2f", f.id, x, y + 1.0, z));
    }

    private void join(String player, Flag f) {
        teams.put(player, f);
        makeTeam(f);
        run("team join ctf_" + f.id + " " + player);
        if (running) run("attribute " + player + " minecraft:waypoint_transmit_range base set 0");
    }

    private void makeTeam(Flag f) {
        run("team add ctf_" + f.id);
        run("team modify ctf_" + f.id + " color " + f.color);
        run("team modify ctf_" + f.id + " friendlyFire false");
    }

    private void autoJoin() {
        if (picked) return;
        for (ServerPlayer p : server.getPlayerList().getPlayers()) {
            String n = p.getScoreboardName();
            if (teams.containsKey(n)) continue;
            long reds = teams.values().stream().filter(t -> t == red).count();
            join(n, reds <= teams.size() - reds ? red : blue);
        }
    }

    private int start(CommandContext<CommandSourceStack> c) {
        if (running) return fail(c, "The event is already running");
        if (red.pos == null || blue.pos == null) return fail(c, "Set both flags first");
        for (Flag f : List.of(red, blue)) {
            makeTeam(f);
            f.score = 0;
            place(f);
        }
        captures.clear();
        running = true;
        left = duration;
        for (var e : teams.entrySet()) {
            run("team join ctf_" + e.getValue().id + " " + e.getKey());
            run("attribute " + e.getKey() + " minecraft:waypoint_transmit_range base set 0");
        }
        autoJoin();
        for (String bar : List.of("ctf:timer", "ctf:top", "ctf:players")) {
            run("bossbar add " + bar + " \"CTF\"");
            run("bossbar set " + bar + " max " + duration);
        }
        run("bossbar set ctf:players color white");
        hud();
        syncArmour();
        run("title @a title \"Capture the Flag!\"");
        return 1;
    }

    private void tick() {
        if (--left <= 0) { end(); return; }
        run("bossbar set ctf:timer value " + left);
        if (left % 20 == 0) { autoJoin(); hud(); }

        for (Flag f : List.of(red, blue)) {
            if (f.carrier == null) continue;
            ServerPlayer p = server.getPlayerList().getPlayerByName(f.carrier);
            if (p == null || !p.isAlive() || p.isSpectator() || !inDim(p, f.dim)) {
                run("say The " + f.name() + " flag has returned to base");
                sendHome(f);
                continue;
            }
            move(f, p.getX(), p.getY(), p.getZ());
            if (left % 10 == 0) {
                run("effect give " + f.carrier + " minecraft:glowing 2 0 true");
                run("effect give " + f.carrier + " minecraft:slowness 2 0 true");
            }
            Flag own = other(f);
            if (at(p, own)) {
                own.score++;
                captures.merge(f.carrier, 1, Integer::sum);
                run("say " + f.carrier + " captured the " + f.name() + " flag!");
                sendHome(f);
                hud();
            }
        }

        for (ServerPlayer p : server.getPlayerList().getPlayers()) {
            String n = p.getScoreboardName();
            Flag mine = teams.get(n);
            if (mine == null || !p.isAlive() || p.isSpectator()) continue;
            Flag enemy = other(mine);
            if (enemy.carrier == null && at(p, enemy)) {
                enemy.carrier = n;
                run("effect give " + n + " minecraft:glowing 2 0 true");
                run("effect give " + n + " minecraft:slowness 2 0 true");
                run("say " + n + " took the " + enemy.name() + " flag!");
            }
        }
    }

    private boolean inDim(ServerPlayer p, String dim) {
        return p.level().dimension().identifier().toString().equals(dim);
    }

    private boolean at(ServerPlayer p, Flag f) {
        double dx = p.getX() - (f.pos.getX() + 0.5), dz = p.getZ() - (f.pos.getZ() + 0.5);
        double dy = p.getY() - (f.pos.getY() + 1);
        return inDim(p, f.dim) && dx * dx + dz * dz <= 2.25 && Math.abs(dy) <= 2.5;
    }

    private static String clock(int ticks) {
        int s = (ticks + 19) / 20;
        return String.format(Locale.ROOT, "%d:%02d:%02d", s / 3600, s / 60 % 60, s % 60);
    }

    private static String text(String t, String color) {
        return "{text:\"" + t + "\",color:\"" + color + "\"}";
    }

    private void hud() {
        Flag first = blue.score > red.score ? blue : red;
        Flag second = other(first);
        run("bossbar set ctf:top name [" + text("1st " + first.name() + ": " + first.score, first.color) + ","
                + text("   2nd " + second.name() + ": " + second.score, second.color) + "]");
        run("bossbar set ctf:top color " + (red.score == blue.score ? "white" : first.color));
        run("bossbar set ctf:top value " + duration);
        run("bossbar set ctf:timer name [" + text("Time left: " + clock(left), "white") + "]");
        run("bossbar set ctf:timer color " + (left > duration / 2 ? "green" : left > duration / 5 ? "yellow" : "red"));
        run("bossbar set ctf:timer value " + left);
        run("bossbar set ctf:timer players @a");

        List<Map.Entry<String, Integer>> best = new ArrayList<>(captures.entrySet());
        best.sort((a, b) -> b.getValue() - a.getValue());
        StringBuilder line = new StringBuilder("Top players:");
        String[] places = {"1st", "2nd", "3rd"};
        for (int i = 0; i < 3; i++) {
            line.append("  ").append(places[i]).append(' ');
            line.append(i < best.size() ? best.get(i).getKey() + " (" + best.get(i).getValue() + ")" : "-");
        }
        run("bossbar set ctf:players name [" + text(line.toString(), "yellow") + "]");
        run("bossbar set ctf:players value " + duration);
        run("bossbar set ctf:top players @a");
        run("bossbar set ctf:players players @a");
    }

    private void end() {
        boolean wasRunning = running;
        running = false;
        if (wasRunning) {
            sendHome(red);
            sendHome(blue);
        String result = red.score == blue.score ? "It's a draw " : (red.score > blue.score ? "RED wins " : "BLUE wins ");
        run("title @a title \"" + result + red.score + "-" + blue.score + "\"");
        run("bossbar remove ctf:timer");
        run("bossbar remove ctf:top");
        run("bossbar remove ctf:players");
        }
        for (String n : teams.keySet()) {
            run("attribute " + n + " minecraft:waypoint_transmit_range base reset");
            run("team leave " + n);
        }
        teams.clear();
        picked = false;
        syncArmour();
        run("kill @e[type=minecraft:item,nbt={Item:{components:{\"minecraft:custom_data\":{ctf:1b}}}}]");
    }

    private void registerChooser() {
        Identifier id = Identifier.fromNamespaceAndPath("ctfflags", "team_chooser");
        ResourceKey<Block> blockKey = ResourceKey.create(Registries.BLOCK, id);
        chooser = Registry.register(BuiltInRegistries.BLOCK, blockKey,
                new Block(BlockBehaviour.Properties.of().setId(blockKey).strength(1.5f).lightLevel(state -> 10)));
        ResourceKey<Item> itemKey = ResourceKey.create(Registries.ITEM, id);
        Registry.register(BuiltInRegistries.ITEM, itemKey,
                new BlockItem(chooser, new Item.Properties().setId(itemKey).useBlockDescriptionPrefix()));
    }

    private boolean onChooser(ServerPlayer p) {
        BlockPos at = p.blockPosition();
        return p.level().getBlockState(at.below()).is(chooser) || p.level().getBlockState(at.below(2)).is(chooser);
    }

    private int split(CommandContext<CommandSourceStack> c) {
        if (running) return fail(c, "End the event before splitting teams");
        List<String> names = new ArrayList<>();
        for (ServerPlayer p : server.getPlayerList().getPlayers()) {
            if (p.isAlive() && !p.isSpectator() && onChooser(p)) names.add(p.getScoreboardName());
        }
        if (names.size() < 2) return fail(c, "At least 2 players need to stand on Team Chooser blocks");
        for (String n : teams.keySet()) run("team leave " + n);
        teams.clear();
        Collections.shuffle(names);
        Flag next = Math.random() < 0.5 ? red : blue;
        for (String n : names) {
            join(n, next);
            next = other(next);
        }
        picked = true;
        syncArmour();
        run("title @a title \"Teams picked!\"");
        return say(c, "Split " + names.size() + " players into two teams");
    }

    private static boolean isTeamItem(ItemStack stack) {
        CustomData data = stack.get(DataComponents.CUSTOM_DATA);
        return data != null && data.copyTag().contains("ctf");
    }

    private static ItemStack teamItem(Item item, int rgb) {
        ItemStack stack = new ItemStack(item);
        CompoundTag tag = new CompoundTag();
        tag.putBoolean("ctf", true);
        stack.set(DataComponents.CUSTOM_DATA, CustomData.of(tag));
        stack.set(DataComponents.DYED_COLOR, new DyedItemColor(rgb));
        return stack;
    }

    private void syncArmour() {
        for (ServerPlayer p : server.getPlayerList().getPlayers()) {
            if (!p.isAlive()) continue;
            String n = p.getScoreboardName();
            Flag f = teams.get(n);
            if (f != null) dress(p, n, f);
            else if (saved.contains(n)) restore(p, n);
        }
    }

    private void dress(ServerPlayer p, String name, Flag f) {
        var ops = server.registryAccess().createSerializationContext(NbtOps.INSTANCE);
        if (!saved.contains(name)) {
            CompoundTag old = new CompoundTag();
            for (EquipmentSlot slot : ARMOUR) {
                ItemStack worn = p.getItemBySlot(slot);
                if (worn.isEmpty() || isTeamItem(worn)) continue;
                old.put(slot.getName(), ItemStack.CODEC.encodeStart(ops, worn).getOrThrow());
            }
            saved.put(name, old);
            // Only swap armour once the old set is safely on disk.
            if (!saveArmour()) {
                saved.remove(name);
                return;
            }
            for (EquipmentSlot slot : ARMOUR) p.setItemSlot(slot, ItemStack.EMPTY);
        }
        Item[] items = {Items.LEATHER_HELMET, Items.LEATHER_CHESTPLATE, Items.LEATHER_LEGGINGS, Items.LEATHER_BOOTS};
        for (int i = 0; i < ARMOUR.length; i++) {
            ItemStack worn = p.getItemBySlot(ARMOUR[i]);
            DyedItemColor dye = worn.get(DataComponents.DYED_COLOR);
            if (isTeamItem(worn) && dye != null && dye.rgb() == f.rgb) continue;
            if (!worn.isEmpty() && !isTeamItem(worn)) giveBack(p, worn.copy());
            p.setItemSlot(ARMOUR[i], teamItem(items[i], f.rgb));
        }
    }

    private void restore(ServerPlayer p, String name) {
        var ops = server.registryAccess().createSerializationContext(NbtOps.INSTANCE);
        var inventory = p.getInventory();
        for (int i = 0; i < inventory.getContainerSize(); i++) {
            if (isTeamItem(inventory.getItem(i))) inventory.setItem(i, ItemStack.EMPTY);
        }
        CompoundTag old = saved.getCompoundOrEmpty(name);
        for (EquipmentSlot slot : ARMOUR) {
            ItemStack extra = p.getItemBySlot(slot).copy();
            Tag tag = old.get(slot.getName());
            ItemStack back = tag == null ? ItemStack.EMPTY : ItemStack.CODEC.parse(ops, tag).result().orElse(ItemStack.EMPTY);
            p.setItemSlot(slot, back);
            if (!extra.isEmpty()) giveBack(p, extra);
        }
        saved.remove(name);
        saveArmour();
    }

    private void giveBack(ServerPlayer p, ItemStack stack) {
        if (!p.getInventory().add(stack)) p.drop(stack, false);
    }

    private Path armourFile() { return server.getWorldPath(LevelResource.ROOT).resolve("ctfarmour.nbt"); }

    private boolean saveArmour() {
        try {
            NbtIo.write(saved, armourFile());
            return true;
        } catch (IOException e) {
            e.printStackTrace();
            return false;
        }
    }

    private void loadArmour() {
        saved = new CompoundTag();
        picked = false;
        running = false;
        try {
            if (Files.exists(armourFile())) saved = NbtIo.read(armourFile());
        } catch (IOException e) {
            e.printStackTrace();
        }
    }

    private Path file() { return server.getWorldPath(LevelResource.ROOT).resolve("ctfflags.properties"); }

    private void save() {
        Properties p = new Properties();
        p.setProperty("duration", String.valueOf(duration));
        for (Flag f : List.of(red, blue)) {
            if (f.pos == null) continue;
            p.setProperty(f.id, f.dim + " " + f.pos.getX() + " " + f.pos.getY() + " " + f.pos.getZ());
        }
        try (Writer w = Files.newBufferedWriter(file())) {
            p.store(w, "Capture the Flag");
        } catch (IOException e) {
            e.printStackTrace();
        }
    }

    private void load() {
        duration = 600 * 20;
        teams.clear();
        Properties p = new Properties();
        if (Files.exists(file())) {
            try (Reader r = Files.newBufferedReader(file())) {
                p.load(r);
            } catch (IOException e) {
                e.printStackTrace();
            }
        }
        duration = Integer.parseInt(p.getProperty("duration", String.valueOf(duration)));
        for (Flag f : List.of(red, blue)) {
            f.pos = null;
            f.carrier = null;
            String v = p.getProperty(f.id);
            if (v == null) continue;
            String[] a = v.split(" ");
            f.dim = a[0];
            f.pos = new BlockPos(Integer.parseInt(a[1]), Integer.parseInt(a[2]), Integer.parseInt(a[3]));
        }
    }
}
