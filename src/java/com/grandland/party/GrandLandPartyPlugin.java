package com.grandland.party;

import net.md_5.bungee.api.ChatMessageType;
import net.md_5.bungee.api.chat.ClickEvent;
import net.md_5.bungee.api.chat.ComponentBuilder;
import net.md_5.bungee.api.chat.HoverEvent;
import net.md_5.bungee.api.chat.TextComponent;
import org.bukkit.Bukkit;
import org.bukkit.ChatColor;
import org.bukkit.Location;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.command.TabCompleter;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Player;
import org.bukkit.entity.Projectile;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.entity.EntityDamageByEntityEvent;
import org.bukkit.event.player.AsyncPlayerChatEvent;
import org.bukkit.event.player.PlayerCommandPreprocessEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.projectiles.ProjectileSource;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

public final class GrandLandPartyPlugin extends JavaPlugin implements Listener, TabCompleter {

    private static final String[] ARROWS = { "\u2191", "\u2197", "\u2192", "\u2198", "\u2193", "\u2199", "\u2190", "\u2196" };

    private int maxPartySize;
    private long inviteExpireMs;

    private final Map<UUID, Party> playerParty = new ConcurrentHashMap<>();
    private final Map<UUID, Invite> pendingInvites = new ConcurrentHashMap<>(); // invitee -> invite
    private final Set<UUID> partyChatToggle = ConcurrentHashMap.newKeySet();
    private final Set<UUID> hudEnabled = ConcurrentHashMap.newKeySet();
    private final Map<UUID, Long> lastPvpCombatMs = new ConcurrentHashMap<>();

    @Override
    public void onEnable() {
        saveDefaultConfig();
        loadSettings();

        getServer().getPluginManager().registerEvents(this, this);
        if (getCommand("party") != null) {
            getCommand("party").setExecutor(this);
            getCommand("party").setTabCompleter(this);
        }
        if (getCommand("pc") != null) {
            getCommand("pc").setExecutor(this);
            getCommand("pc").setTabCompleter(this);
        }

        // Actionbar friend-locator HUD updater every 20 ticks (1 second)
        Bukkit.getScheduler().runTaskTimer(this, this::tickHud, 20L, 20L);

        getLogger().info("GrandLandParty v" + getDescription().getVersion() + " enabled (max-size=" + maxPartySize + ").");
    }

    @Override
    public void onDisable() {
        playerParty.clear();
        pendingInvites.clear();
        partyChatToggle.clear();
        hudEnabled.clear();
        lastPvpCombatMs.clear();
    }

    private void loadSettings() {
        reloadConfig();
        this.maxPartySize = Math.max(2, getConfig().getInt("max-party-size", 8));
        this.inviteExpireMs = Math.max(15L, getConfig().getLong("invite-expire-seconds", 60L)) * 1000L;
    }

    // -------------------- Public Cross-Plugin API --------------------

    public UUID getPartyLeader(UUID playerUuid) {
        Party p = playerParty.get(playerUuid);
        return p != null ? p.leader : null;
    }

    public Set<UUID> getPartyMemberIds(UUID playerUuid) {
        Party p = playerParty.get(playerUuid);
        if (p == null) return Collections.emptySet();
        return new LinkedHashSet<>(p.members);
    }

    // -------------------- Events --------------------

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onEntityDamageByEntity(EntityDamageByEntityEvent event) {
        if (!(event.getEntity() instanceof Player victim)) return;
        Player attacker = resolveAttacker(event.getDamager());
        if (attacker == null || attacker.getUniqueId().equals(victim.getUniqueId())) return;

        Party p1 = playerParty.get(victim.getUniqueId());
        Party p2 = playerParty.get(attacker.getUniqueId());
        if (p1 != null && p1 == p2 && !p1.friendlyFire) {
            event.setCancelled(true);
            return;
        }
        long now = System.currentTimeMillis();
        lastPvpCombatMs.put(victim.getUniqueId(), now);
        lastPvpCombatMs.put(attacker.getUniqueId(), now);
    }

    private static Player resolveAttacker(Entity damager) {
        if (damager instanceof Player p) return p;
        if (damager instanceof Projectile proj) {
            ProjectileSource src = proj.getShooter();
            if (src instanceof Player p) return p;
        }
        return null;
    }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void onPlayerChat(AsyncPlayerChatEvent event) {
        Player player = event.getPlayer();
        if (!partyChatToggle.contains(player.getUniqueId())) return;

        Party party = playerParty.get(player.getUniqueId());
        if (party == null) {
            partyChatToggle.remove(player.getUniqueId());
            return;
        }

        event.setCancelled(true);
        String msg = event.getMessage();
        Bukkit.getScheduler().runTask(this, () -> sendPartyChat(party, player, msg));
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onPlayerQuit(PlayerQuitEvent event) {
        UUID uuid = event.getPlayer().getUniqueId();
        pendingInvites.remove(uuid);
        partyChatToggle.remove(uuid);
        hudEnabled.remove(uuid);
        lastPvpCombatMs.remove(uuid);

        Party party = playerParty.get(uuid);
        if (party != null) {
            // Keep player in party while offline unless all members are offline; notify online members
            boolean anyOnline = false;
            for (UUID m : party.members) {
                if (!m.equals(uuid)) {
                    Player other = Bukkit.getPlayer(m);
                    if (other != null && other.isOnline()) {
                        anyOnline = true;
                        other.sendMessage(color("&8[&bParty&8] &e" + event.getPlayer().getName() + " &7went offline."));
                    }
                }
            }
            if (!anyOnline) {
                disbandParty(party, null);
            }
        }
    }

    // -------------------- Actionbar Friend Locator HUD --------------------

    private void tickHud() {
        if (hudEnabled.isEmpty()) return;

        Iterator<UUID> it = hudEnabled.iterator();
        while (it.hasNext()) {
            UUID uuid = it.next();
            Player viewer = Bukkit.getPlayer(uuid);
            if (viewer == null || !viewer.isOnline()) {
                it.remove();
                continue;
            }
            Party party = playerParty.get(uuid);
            if (party == null) {
                it.remove();
                continue;
            }

            Location viewerLoc = viewer.getLocation();
            StringBuilder sb = new StringBuilder();
            int shown = 0;

            for (UUID memberId : party.members) {
                if (memberId.equals(uuid)) continue;
                Player mate = Bukkit.getPlayer(memberId);
                if (mate == null || !mate.isOnline()) continue;

                if (shown > 0) sb.append(color(" &8| "));
                if (mate.getWorld().equals(viewer.getWorld())) {
                    Location mateLoc = mate.getLocation();
                    int dist = (int) Math.round(viewerLoc.distance(mateLoc));
                    String arrow = directionArrow(viewerLoc, mateLoc);
                    sb.append(color("&e" + mate.getName() + " &a" + arrow + " " + dist + "m"));
                } else {
                    sb.append(color("&e" + mate.getName() + " &7(" + friendlyWorld(mate.getWorld().getName()) + ")"));
                }
                shown++;
                if (shown >= 4) break;
            }

            if (shown == 0) continue;
            String line = color("&bParty: ") + sb;
            viewer.spigot().sendMessage(ChatMessageType.ACTION_BAR, TextComponent.fromLegacyText(line));
        }
    }

    private static String directionArrow(Location from, Location to) {
        double dx = to.getX() - from.getX();
        double dz = to.getZ() - from.getZ();
        if (dx * dx + dz * dz < 1.0) return "\u2022";
        // Minecraft yaw: 0 = South (+Z), 90 = West (-X), 180 = North (-Z), 270 = East (+X)
        double targetYaw = Math.toDegrees(Math.atan2(-dx, dz));
        double rel = (targetYaw - from.getYaw()) % 360.0;
        if (rel < 0) rel += 360.0;
        int idx = (int) Math.round(rel / 45.0) % 8;
        return ARROWS[idx];
    }

    private static String friendlyWorld(String name) {
        return switch (name) {
            case "world" -> "Overworld";
            case "world_nether" -> "Nether";
            case "world_the_end" -> "End";
            case "Lobby" -> "Lobby";
            default -> name;
        };
    }

    // -------------------- Commands --------------------

    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        if (command.getName().equalsIgnoreCase("pc")) {
            if (!(sender instanceof Player player)) {
                sender.sendMessage("Only players can use /pc.");
                return true;
            }
            if (!hasUsePerm(player)) {
                player.sendMessage(color("&cNo permission."));
                return true;
            }
            if (args.length == 0) {
                togglePartyChat(player);
            } else {
                Party party = playerParty.get(player.getUniqueId());
                if (party == null) {
                    player.sendMessage(color("&8[&bParty&8] &cYou are not in a party."));
                    return true;
                }
                sendPartyChat(party, player, String.join(" ", args));
            }
            return true;
        }

        if (args.length > 0 && args[0].equalsIgnoreCase("reload")) {
            if (!sender.hasPermission("grandlandparty.admin")) {
                sender.sendMessage(color("&cNo permission."));
                return true;
            }
            loadSettings();
            sender.sendMessage(color("&8[&bParty&8] &aReloaded config (max-size=" + maxPartySize + ")."));
            return true;
        }

        if (!(sender instanceof Player player)) {
            sender.sendMessage("Only players can use /party.");
            return true;
        }
        if (!hasUsePerm(player)) {
            player.sendMessage(color("&cNo permission."));
            return true;
        }

        if (args.length == 0 || args[0].equalsIgnoreCase("help")) {
            sendHelp(player);
            return true;
        }

        String sub = args[0].toLowerCase(Locale.ROOT);
        switch (sub) {
            case "create" -> handleCreate(player);
            case "invite", "add" -> handleInvite(player, args);
            case "accept", "join" -> handleAccept(player);
            case "decline", "deny" -> handleDecline(player);
            case "leave" -> handleLeave(player);
            case "kick", "remove" -> handleKick(player, args);
            case "promote", "leader" -> handlePromote(player, args);
            case "disband" -> handleDisband(player);
            case "list", "info" -> handleList(player);
            case "chat", "c" -> {
                if (args.length == 1) togglePartyChat(player);
                else {
                    Party p = playerParty.get(player.getUniqueId());
                    if (p == null) player.sendMessage(color("&8[&bParty&8] &cYou are not in a party."));
                    else sendPartyChat(p, player, String.join(" ", Arrays.copyOfRange(args, 1, args.length)));
                }
            }
            case "coords", "loc", "where" -> handleCoords(player);
            case "hud", "track", "locator" -> handleHud(player);
            case "ff", "pvp", "friendlyfire" -> handleFriendlyFire(player);
            case "summon", "tpa" -> handleSummon(player, args);
            default -> sendHelp(player);
        }
        return true;
    }

    private void handleCreate(Player player) {
        if (playerParty.containsKey(player.getUniqueId())) {
            player.sendMessage(color("&8[&bParty&8] &cYou are already in a party! Use &e/party list &cor &e/party leave&c."));
            return;
        }
        Party party = new Party(player.getUniqueId());
        playerParty.put(player.getUniqueId(), party);
        hudEnabled.add(player.getUniqueId());
        player.sendMessage(color("&8[&bParty&8] &aParty created! Invite friends with &e/party invite <player>&a. &7(Friend HUD enabled — toggle with /party hud)"));
    }

    private void handleInvite(Player player, String[] args) {
        if (args.length < 2) {
            player.sendMessage(color("&cUsage: /party invite <player>"));
            return;
        }
        Party party = playerParty.get(player.getUniqueId());
        if (party == null) {
            party = new Party(player.getUniqueId());
            playerParty.put(player.getUniqueId(), party);
            hudEnabled.add(player.getUniqueId());
        } else if (!party.leader.equals(player.getUniqueId())) {
            player.sendMessage(color("&8[&bParty&8] &cOnly the party leader can invite players."));
            return;
        }

        if (party.members.size() >= maxPartySize) {
            player.sendMessage(color("&8[&bParty&8] &cYour party is full (&e" + maxPartySize + "/" + maxPartySize + "&c)."));
            return;
        }

        Player target = Bukkit.getPlayerExact(args[1]);
        if (target == null || !target.isOnline()) {
            player.sendMessage(color("&8[&bParty&8] &cPlayer not found or offline: &e" + args[1]));
            return;
        }
        if (target.getUniqueId().equals(player.getUniqueId())) {
            player.sendMessage(color("&8[&bParty&8] &cYou can't invite yourself."));
            return;
        }
        if (playerParty.containsKey(target.getUniqueId())) {
            player.sendMessage(color("&8[&bParty&8] &e" + target.getName() + " &cis already in a party."));
            return;
        }

        pendingInvites.put(target.getUniqueId(), new Invite(party, player.getName(), System.currentTimeMillis() + inviteExpireMs));
        player.sendMessage(color("&8[&bParty&8] &aInvited &e" + target.getName() + " &ato your party!"));

        if (target.getName().startsWith(".")) {
            target.sendMessage(color("&8[&bParty&8] &e" + player.getName() + " &ainvited you to their party! &7Type &a/party accept &7or &c/party decline&7."));
            return;
        }
        TextComponent msg = new TextComponent(color("&8[&bParty&8] &e" + player.getName() + " &ainvited you to their party! "));
        TextComponent accept = new TextComponent(color("&a&l[Accept]"));
        accept.setClickEvent(new ClickEvent(ClickEvent.Action.RUN_COMMAND, "/party accept"));
        accept.setHoverEvent(new HoverEvent(HoverEvent.Action.SHOW_TEXT, new ComponentBuilder(color("&aClick to join " + player.getName() + "'s party")).create()));
        TextComponent sep = new TextComponent(color(" &8| "));
        TextComponent deny = new TextComponent(color("&c[Decline]"));
        deny.setClickEvent(new ClickEvent(ClickEvent.Action.RUN_COMMAND, "/party decline"));
        deny.setHoverEvent(new HoverEvent(HoverEvent.Action.SHOW_TEXT, new ComponentBuilder(color("&cClick to decline")).create()));
        msg.addExtra(accept);
        msg.addExtra(sep);
        msg.addExtra(deny);
        target.spigot().sendMessage(msg);
    }

    private void handleAccept(Player player) {
        if (playerParty.containsKey(player.getUniqueId())) {
            player.sendMessage(color("&8[&bParty&8] &cLeave your current party first (&e/party leave&c)."));
            return;
        }
        Invite inv = pendingInvites.remove(player.getUniqueId());
        if (inv == null || System.currentTimeMillis() > inv.expiresAt) {
            player.sendMessage(color("&8[&bParty&8] &cYou have no pending party invite (or it expired)."));
            return;
        }
        Party party = inv.party;
        if (party.disbanded || party.members.isEmpty()) {
            player.sendMessage(color("&8[&bParty&8] &cThat party no longer exists."));
            return;
        }
        if (party.members.size() >= maxPartySize) {
            player.sendMessage(color("&8[&bParty&8] &cThat party is already full."));
            return;
        }

        party.members.add(player.getUniqueId());
        playerParty.put(player.getUniqueId(), party);
        hudEnabled.add(player.getUniqueId());

        broadcastParty(party, "&8[&bParty&8] &e" + player.getName() + " &ajoined the party! &7(" + party.members.size() + "/" + maxPartySize + ")");
        player.sendMessage(color("&7Tip: Use &e/pc <msg> &7for party chat, &e/party coords &7for coordinates, & &e/party hud &7to toggle the live direction HUD."));
    }

    private void handleDecline(Player player) {
        Invite inv = pendingInvites.remove(player.getUniqueId());
        if (inv == null) {
            player.sendMessage(color("&8[&bParty&8] &7No pending party invite."));
            return;
        }
        player.sendMessage(color("&8[&bParty&8] &7Declined party invite from &e" + inv.inviterName + "&7."));
    }

    private void handleLeave(Player player) {
        Party party = playerParty.remove(player.getUniqueId());
        if (party == null) {
            player.sendMessage(color("&8[&bParty&8] &cYou are not in a party."));
            return;
        }
        partyChatToggle.remove(player.getUniqueId());
        hudEnabled.remove(player.getUniqueId());
        party.members.remove(player.getUniqueId());

        player.sendMessage(color("&8[&bParty&8] &eYou left the party."));
        if (party.members.isEmpty()) {
            party.disbanded = true;
            return;
        }

        broadcastParty(party, "&8[&bParty&8] &e" + player.getName() + " &7left the party.");
        if (party.leader.equals(player.getUniqueId())) {
            UUID newLeader = party.members.iterator().next();
            party.leader = newLeader;
            String name = Bukkit.getOfflinePlayer(newLeader).getName();
            broadcastParty(party, "&8[&bParty&8] &e" + (name != null ? name : "A member") + " &ais now the party leader.");
        }
    }

    private void handleKick(Player player, String[] args) {
        Party party = playerParty.get(player.getUniqueId());
        if (party == null || !party.leader.equals(player.getUniqueId())) {
            player.sendMessage(color("&8[&bParty&8] &cOnly the party leader can kick members."));
            return;
        }
        if (args.length < 2) {
            player.sendMessage(color("&cUsage: /party kick <player>"));
            return;
        }
        UUID targetId = findMemberByName(party, args[1]);
        if (targetId == null || targetId.equals(player.getUniqueId())) {
            player.sendMessage(color("&8[&bParty&8] &cThat player is not in your party."));
            return;
        }
        party.members.remove(targetId);
        playerParty.remove(targetId);
        partyChatToggle.remove(targetId);
        hudEnabled.remove(targetId);

        Player target = Bukkit.getPlayer(targetId);
        String name = target != null ? target.getName() : args[1];
        if (target != null && target.isOnline()) {
            target.sendMessage(color("&8[&bParty&8] &cYou were kicked from the party."));
        }
        broadcastParty(party, "&8[&bParty&8] &e" + name + " &cwas kicked from the party.");
    }

    private void handlePromote(Player player, String[] args) {
        Party party = playerParty.get(player.getUniqueId());
        if (party == null || !party.leader.equals(player.getUniqueId())) {
            player.sendMessage(color("&8[&bParty&8] &cOnly the party leader can promote a new leader."));
            return;
        }
        if (args.length < 2) {
            player.sendMessage(color("&cUsage: /party promote <player>"));
            return;
        }
        UUID targetId = findMemberByName(party, args[1]);
        if (targetId == null || targetId.equals(player.getUniqueId())) {
            player.sendMessage(color("&8[&bParty&8] &cThat player is not in your party."));
            return;
        }
        party.leader = targetId;
        String name = Bukkit.getOfflinePlayer(targetId).getName();
        broadcastParty(party, "&8[&bParty&8] &e" + (name != null ? name : args[1]) + " &ais now the party leader!");
    }

    private void handleDisband(Player player) {
        Party party = playerParty.get(player.getUniqueId());
        if (party == null || !party.leader.equals(player.getUniqueId())) {
            player.sendMessage(color("&8[&bParty&8] &cOnly the party leader can disband the party."));
            return;
        }
        disbandParty(party, "&8[&bParty&8] &cThe party was disbanded by &e" + player.getName() + "&c.");
    }

    private void disbandParty(Party party, String reason) {
        party.disbanded = true;
        for (UUID m : new ArrayList<>(party.members)) {
            playerParty.remove(m);
            partyChatToggle.remove(m);
            hudEnabled.remove(m);
            if (reason != null) {
                Player p = Bukkit.getPlayer(m);
                if (p != null && p.isOnline()) p.sendMessage(color(reason));
            }
        }
        party.members.clear();
    }

    private void handleList(Player player) {
        Party party = playerParty.get(player.getUniqueId());
        if (party == null) {
            player.sendMessage(color("&8[&bParty&8] &7You are not in a party. Run &e/party invite <player> &7to start one!"));
            return;
        }
        player.sendMessage(color("&8&m-----------------------------------------------------"));
        player.sendMessage(color("&b&lParty Members &7(" + party.members.size() + "/" + maxPartySize
            + ") &8| &7Friendly Fire: " + (party.friendlyFire ? "&cON" : "&aOFF")));
        for (UUID m : party.members) {
            Player online = Bukkit.getPlayer(m);
            boolean isLeader = m.equals(party.leader);
            String crown = isLeader ? "&6\u2605 " : "&7\u2022 ";
            if (online != null && online.isOnline()) {
                player.sendMessage(color(crown + "&e" + online.getName() + " &a(Online &7— " + friendlyWorld(online.getWorld().getName()) + "&a)"));
            } else {
                String name = Bukkit.getOfflinePlayer(m).getName();
                player.sendMessage(color(crown + "&8" + (name != null ? name : "Unknown") + " (Offline)"));
            }
        }
        player.sendMessage(color("&8&m-----------------------------------------------------"));
    }

    private void handleCoords(Player player) {
        Party party = playerParty.get(player.getUniqueId());
        if (party == null) {
            player.sendMessage(color("&8[&bParty&8] &cYou are not in a party."));
            return;
        }
        player.sendMessage(color("&b&lParty Locations:"));
        Location myLoc = player.getLocation();
        for (UUID m : party.members) {
            Player mate = Bukkit.getPlayer(m);
            if (mate == null || !mate.isOnline()) continue;
            Location l = mate.getLocation();
            String distStr = mate.getUniqueId().equals(player.getUniqueId())
                ? "&7(you)"
                : (mate.getWorld().equals(player.getWorld())
                    ? "&a(" + (int) Math.round(myLoc.distance(l)) + "m away)"
                    : "&7(" + friendlyWorld(mate.getWorld().getName()) + ")");
            player.sendMessage(color("&7\u2022 &e" + mate.getName() + "&7: &f" + l.getBlockX() + ", " + l.getBlockY() + ", " + l.getBlockZ()
                + " &8[" + friendlyWorld(l.getWorld().getName()) + "] " + distStr));
        }
    }

    private void handleHud(Player player) {
        if (!playerParty.containsKey(player.getUniqueId())) {
            player.sendMessage(color("&8[&bParty&8] &cJoin or create a party first to use the Friend Locator HUD."));
            return;
        }
        if (hudEnabled.remove(player.getUniqueId())) {
            player.sendMessage(color("&8[&bParty&8] &eFriend Locator HUD turned &cOFF&e."));
        } else {
            hudEnabled.add(player.getUniqueId());
            player.sendMessage(color("&8[&bParty&8] &aFriend Locator HUD turned &aON &7(shows live direction & distance to party members)."));
        }
    }

    private void handleFriendlyFire(Player player) {
        Party party = playerParty.get(player.getUniqueId());
        if (party == null || !party.leader.equals(player.getUniqueId())) {
            player.sendMessage(color("&8[&bParty&8] &cOnly the party leader can toggle friendly fire."));
            return;
        }
        party.friendlyFire = !party.friendlyFire;
        broadcastParty(party, "&8[&bParty&8] &7Friendly Fire is now " + (party.friendlyFire ? "&cON" : "&aOFF (Protected)") + "&7.");
    }

    private static boolean isSummonRestrictedWorld(String worldName) {
        if (worldName == null) return false;
        String low = worldName.toLowerCase(Locale.ROOT);
        return low.startsWith("mining_world") || low.startsWith("resource_world");
    }

    private static void dispatchTpaHereWithFee(Player leader, Player target) {
        String raw = "/tpahere " + target.getName();
        PlayerCommandPreprocessEvent pre = new PlayerCommandPreprocessEvent(leader, raw);
        Bukkit.getPluginManager().callEvent(pre);
        if (pre.isCancelled()) return;
        String msg = pre.getMessage();
        if (msg == null || msg.isBlank()) return;
        leader.performCommand(msg.startsWith("/") ? msg.substring(1) : msg);
    }

    private void handleSummon(Player player, String[] args) {
        Party party = playerParty.get(player.getUniqueId());
        if (party == null || !party.leader.equals(player.getUniqueId())) {
            player.sendMessage(color("&8[&bParty&8] &cOnly the party leader can use &e/party summon&c."));
            return;
        }
        if (isSummonRestrictedWorld(player.getWorld().getName())) {
            player.sendMessage(color("&8[&bParty&8] &cYou cannot use &e/party summon &cinside Extraction Raids or State Quarry worlds!"));
            return;
        }
        long sincePvp = System.currentTimeMillis() - lastPvpCombatMs.getOrDefault(player.getUniqueId(), 0L);
        if (sincePvp < 60_000L) {
            long leftSec = Math.max(1L, (60_000L - sincePvp + 999L) / 1000L);
            player.sendMessage(color("&8[&bParty&8] &cYou cannot use &e/party summon &cduring PvP combat! Wait &e" + leftSec + "s&c."));
            return;
        }

        if (args.length >= 2) {
            UUID targetId = findMemberByName(party, args[1]);
            Player target = targetId != null ? Bukkit.getPlayer(targetId) : null;
            if (target == null || !target.isOnline() || target.getUniqueId().equals(player.getUniqueId())) {
                player.sendMessage(color("&8[&bParty&8] &cThat party member is not online."));
                return;
            }
            if (isSummonRestrictedWorld(target.getWorld().getName())) {
                player.sendMessage(color("&8[&bParty&8] &c" + target.getName() + " is inside an Extraction Raid or Quarry shift and cannot be summoned!"));
                return;
            }
            // Fires preprocess event so RankHomeCost records and charges normal /tpahere rank fees!
            dispatchTpaHereWithFee(player, target);
            return;
        }

        int sent = 0;
        int skippedRestricted = 0;
        for (UUID m : party.members) {
            if (m.equals(player.getUniqueId())) continue;
            Player mate = Bukkit.getPlayer(m);
            if (mate != null && mate.isOnline()) {
                if (isSummonRestrictedWorld(mate.getWorld().getName())) {
                    skippedRestricted++;
                    continue;
                }
                dispatchTpaHereWithFee(player, mate);
                sent++;
            }
        }
        if (sent == 0) {
            if (skippedRestricted > 0) {
                player.sendMessage(color("&8[&bParty&8] &eSkipped " + skippedRestricted + " member(s) currently inside Extraction or Quarry."));
            } else {
                player.sendMessage(color("&8[&bParty&8] &7No other party members are online to summon."));
            }
        } else if (skippedRestricted > 0) {
            player.sendMessage(color("&8[&bParty&8] &7(Skipped " + skippedRestricted + " member(s) currently inside Extraction or Quarry.)"));
        }
    }

    private void togglePartyChat(Player player) {
        if (!playerParty.containsKey(player.getUniqueId())) {
            player.sendMessage(color("&8[&bParty&8] &cYou are not in a party."));
            return;
        }
        if (partyChatToggle.remove(player.getUniqueId())) {
            player.sendMessage(color("&8[&bParty&8] &7Party chat toggle &cOFF &7(normal chat restored)."));
        } else {
            partyChatToggle.add(player.getUniqueId());
            player.sendMessage(color("&8[&bParty&8] &aParty chat toggle &aON &7(messages go to your party; run &e/pc &7again to toggle off)."));
        }
    }

    private void sendPartyChat(Party party, Player sender, String message) {
        String line = color("&8[&bParty&8] &e" + sender.getName() + "&7: &f" + message);
        for (UUID m : party.members) {
            Player p = Bukkit.getPlayer(m);
            if (p != null && p.isOnline()) {
                p.sendMessage(line);
            }
        }
    }

    private void broadcastParty(Party party, String colored) {
        String msg = color(colored);
        for (UUID m : party.members) {
            Player p = Bukkit.getPlayer(m);
            if (p != null && p.isOnline()) {
                p.sendMessage(msg);
            }
        }
    }

    private void sendHelp(Player player) {
        player.sendMessage(color("&8&m-----------------------------------------------------"));
        player.sendMessage(color("&b&lGrand Land Parties &7(Friends & Private Tracking)"));
        player.sendMessage(color("&7\u2022 &e/party invite <player> &7\u2014 Invite a friend (auto-creates party)"));
        player.sendMessage(color("&7\u2022 &e/party accept &7/ &e/party decline &7\u2014 Respond to an invite"));
        player.sendMessage(color("&7\u2022 &e/party coords &7\u2014 View party members' exact coordinates"));
        player.sendMessage(color("&7\u2022 &e/party hud &7\u2014 Toggle live direction & distance actionbar HUD"));
        player.sendMessage(color("&7\u2022 &e/pc <msg> &7(or &e/pc &7to toggle) \u2014 Private party chat"));
        player.sendMessage(color("&7\u2022 &e/party summon [player] &7\u2014 Send &e/tpahere &7to party (uses normal rank fee)"));
        player.sendMessage(color("&7\u2022 &e/party ff &7\u2014 Toggle friendly fire &7| &e/party list &7| &e/party leave"));
        player.sendMessage(color("&8&m-----------------------------------------------------"));
    }

    @Override
    public List<String> onTabComplete(CommandSender sender, Command command, String alias, String[] args) {
        if (command.getName().equalsIgnoreCase("pc")) return Collections.emptyList();
        if (args.length == 1) {
            List<String> subs = new ArrayList<>(Arrays.asList(
                "create", "invite", "accept", "decline", "leave", "kick",
                "promote", "disband", "list", "chat", "coords", "hud", "ff", "summon", "help"
            ));
            if (sender.hasPermission("grandlandparty.admin")) subs.add("reload");
            String pre = args[0].toLowerCase(Locale.ROOT);
            subs.removeIf(s -> !s.startsWith(pre));
            return subs;
        }
        if (args.length == 2 && Arrays.asList("invite", "kick", "promote", "summon").contains(args[0].toLowerCase(Locale.ROOT))) {
            List<String> names = new ArrayList<>();
            String pre = args[1].toLowerCase(Locale.ROOT);
            for (Player p : Bukkit.getOnlinePlayers()) {
                if (p.getName().toLowerCase(Locale.ROOT).startsWith(pre)) names.add(p.getName());
            }
            return names;
        }
        return Collections.emptyList();
    }

    private boolean hasUsePerm(Player player) {
        return player.hasPermission("grandlandparty.use") || player.hasPermission("grandlandparty.admin");
    }

    private static UUID findMemberByName(Party party, String name) {
        for (UUID m : party.members) {
            Player online = Bukkit.getPlayer(m);
            if (online != null && online.getName().equalsIgnoreCase(name)) return m;
            String off = Bukkit.getOfflinePlayer(m).getName();
            if (off != null && off.equalsIgnoreCase(name)) return m;
        }
        return null;
    }

    private static String color(String s) {
        return ChatColor.translateAlternateColorCodes('&', s);
    }

    private static final class Party {
        UUID leader;
        final Set<UUID> members = new LinkedHashSet<>();
        boolean friendlyFire = false;
        boolean disbanded = false;

        Party(UUID leader) {
            this.leader = leader;
            this.members.add(leader);
        }
    }

    private static final class Invite {
        final Party party;
        final String inviterName;
        final long expiresAt;

        Invite(Party party, String inviterName, long expiresAt) {
            this.party = party;
            this.inviterName = inviterName;
            this.expiresAt = expiresAt;
        }
    }
}
