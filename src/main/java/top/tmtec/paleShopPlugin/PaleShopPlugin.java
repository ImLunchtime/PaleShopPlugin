package top.tmtec.paleShopPlugin;

import io.papermc.paper.dialog.Dialog;
import io.papermc.paper.registry.data.dialog.ActionButton;
import io.papermc.paper.registry.data.dialog.DialogBase;
import io.papermc.paper.registry.data.dialog.DialogInstancesProvider;
import io.papermc.paper.registry.data.dialog.action.DialogAction;
import io.papermc.paper.registry.data.dialog.type.DialogType;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.event.ClickEvent;
import net.kyori.adventure.text.format.NamedTextColor;
import org.bukkit.ChatColor;
import org.bukkit.Material;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.ItemStack;
import org.bukkit.plugin.java.JavaPlugin;

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

public final class PaleShopPlugin extends JavaPlugin {

    private static final int MAX_PURCHASE_QUANTITY = 64;
    private final Map<String, ShopItem> shopItems = new LinkedHashMap<>();
    private Dialog shopDialog;
    private PurchaseHistoryStore purchaseHistoryStore;
    private String dialogTitle;
    private String dialogExternalTitle;

    @Override
    public void onEnable() {
        saveDefaultConfig();
        this.purchaseHistoryStore = new PurchaseHistoryStore(this);
        reloadShopData();
    }

    @Override
    public void onDisable() {
        this.shopDialog = null;
    }

    @Override
    public boolean onCommand(final CommandSender sender, final Command command, final String label, final String[] args) {
        if (!"shop".equalsIgnoreCase(command.getName())) {
            return false;
        }

        if (args.length > 0) {
            final String subCommand = args[0].toLowerCase(Locale.ROOT);
            if ("buy".equals(subCommand)) {
                if (!(sender instanceof Player player)) {
                    sender.sendMessage(ChatColor.RED + "只有玩家可以购买商品。");
                    return true;
                }
                return handleBuyCommand(player, args);
            }
            if ("confirm".equals(subCommand)) {
                if (!(sender instanceof Player player)) {
                    sender.sendMessage(ChatColor.RED + "只有玩家可以使用确认菜单。");
                    return true;
                }
                return handleConfirmCommand(player, args);
            }
            if ("close".equals(subCommand)) {
                return true;
            }
        }

        if (!(sender instanceof Player player)) {
            sender.sendMessage(ChatColor.RED + "只有玩家可以使用这个命令。");
            return true;
        }

        player.showDialog(this.shopDialog);
        return true;
    }

    private void reloadShopData() {
        reloadConfig();
        loadShopItems();
        this.shopDialog = createShopDialog();
    }

    private void loadShopItems() {
        this.shopItems.clear();
        this.dialogTitle = getConfig().getString("dialog.title", "Pale Shop");
        this.dialogExternalTitle = getConfig().getString("dialog.external-title", "PaleShopPlugin");

        final ConfigurationSection shopItemsSection = getConfig().getConfigurationSection("shop-items");
        if (shopItemsSection == null) {
            return;
        }

        for (final String key : shopItemsSection.getKeys(false)) {
            final ConfigurationSection section = shopItemsSection.getConfigurationSection(key);
            if (section == null) {
                continue;
            }
            if (key.contains(".")) {
                getLogger().warning("商品 ID 不能包含点号: " + key);
                continue;
            }

            final String itemId = key.toLowerCase(Locale.ROOT);
            final String displayName = section.getString("display-name", itemId);
            final ItemDefinition cost = readItem(section.getConfigurationSection("cost"), itemId, "cost");
            final ItemDefinition reward = readItem(section.getConfigurationSection("reward"), itemId, "reward");
            if (cost == null || reward == null) {
                continue;
            }

            PurchaseLimit limit = null;
            final ConfigurationSection limitSection = section.getConfigurationSection("limit");
            if (limitSection != null) {
                final long hours = limitSection.getLong("hours", 0L);
                final int max = limitSection.getInt("max", 0);
                if (hours > 0 && max > 0) {
                    limit = new PurchaseLimit(hours, max);
                } else {
                    getLogger().warning("商品 " + itemId + " 的限购配置无效，已忽略。");
                }
            }

            this.shopItems.put(itemId, new ShopItem(itemId, displayName, cost, reward, limit));
        }
    }

    private ItemDefinition readItem(final ConfigurationSection section, final String itemId, final String pathLabel) {
        if (section == null) {
            getLogger().warning("商品 " + itemId + " 缺少 " + pathLabel + " 配置。");
            return null;
        }
        final String materialName = section.getString("material");
        final Material material = materialName == null ? null : Material.matchMaterial(materialName);
        if (material == null || !material.isItem()) {
            getLogger().warning("商品 " + itemId + " 的 " + pathLabel + ".material 无效: " + materialName);
            return null;
        }
        final int amount = section.getInt("amount", 0);
        if (amount <= 0) {
            getLogger().warning("商品 " + itemId + " 的 " + pathLabel + ".amount 必须大于 0。");
            return null;
        }
        return new ItemDefinition(material, amount);
    }

    private boolean handleBuyCommand(final Player player, final String[] args) {
        if (args.length < 2) {
            player.sendMessage(ChatColor.RED + "用法: /shop buy <商品ID> [数量]");
            return true;
        }

        final String itemId = args[1].toLowerCase(Locale.ROOT);
        final ShopItem item = this.shopItems.get(itemId);
        if (item == null) {
            player.sendMessage(ChatColor.RED + "未找到该商品: " + itemId);
            return true;
        }

        final int quantity = parseQuantity(args.length >= 3 ? args[2] : "1");
        if (quantity <= 0) {
            player.sendMessage(ChatColor.RED + "数量必须大于 0。");
            return true;
        }

        final PurchaseOutcome outcome = executePurchase(player, item, quantity);
        player.showDialog(createPurchaseResultDialog(item, quantity, outcome));
        return true;
    }

    private boolean handleConfirmCommand(final Player player, final String[] args) {
        if (args.length < 2) {
            player.sendMessage(ChatColor.RED + "用法: /shop confirm <商品ID> [数量]");
            return true;
        }
        final String itemId = args[1].toLowerCase(Locale.ROOT);
        final ShopItem item = this.shopItems.get(itemId);
        if (item == null) {
            player.sendMessage(ChatColor.RED + "未找到该商品: " + itemId);
            return true;
        }
        final int quantity = parseQuantity(args.length >= 3 ? args[2] : "1");
        if (quantity <= 0) {
            player.sendMessage(ChatColor.RED + "数量必须大于 0。");
            return true;
        }
        player.showDialog(createConfirmDialog(item, quantity));
        return true;
    }

    private PurchaseOutcome executePurchase(final Player player, final ShopItem item, final int quantity) {
        final int totalCost = item.cost().amount() * quantity;
        final int totalReward = item.reward().amount() * quantity;
        final int available = countItems(player.getInventory(), item.cost().material());
        if (available < totalCost) {
            final Component message = Component.text("材料不足，需要 ", NamedTextColor.RED)
                    .append(formatItemComponent(totalCost, item.cost().material(), NamedTextColor.RED))
                    .append(Component.text("。", NamedTextColor.RED));
            return new PurchaseOutcome(false, message);
        }

        final PurchaseLimit limit = item.limit();
        final long now = System.currentTimeMillis();
        if (limit != null) {
            final int purchased = this.purchaseHistoryStore.countPurchasedQuantityWithin(
                    player.getUniqueId(),
                    item.id(),
                    limit.windowMillis(),
                    now
            );
            if (purchased + quantity > limit.maxPurchases()) {
                final int remaining = Math.max(0, limit.maxPurchases() - purchased);
                return new PurchaseOutcome(
                        false,
                        Component.text("该商品限购：每 " + limit.windowHours() + " 小时最多 "
                                + limit.maxPurchases() + " 个，当前窗口剩余 " + remaining + " 个。", NamedTextColor.RED)
                );
            }
        }

        removeItems(player.getInventory(), item.cost().material(), totalCost);
        giveItem(player, new ItemDefinition(item.reward().material(), totalReward));
        if (limit != null) {
            this.purchaseHistoryStore.recordPurchase(player.getUniqueId(), item.id(), now, quantity);
        }

        return new PurchaseOutcome(true, Component.text("购买成功。", NamedTextColor.GREEN));
    }

    private int parseQuantity(final String rawValue) {
        try {
            final double value = Double.parseDouble(rawValue);
            return (int) Math.floor(value);
        } catch (final NumberFormatException ignored) {
            return -1;
        }
    }

    private int countItems(final Inventory inventory, final Material material) {
        int total = 0;
        for (final ItemStack stack : inventory.getContents()) {
            if (stack != null && stack.getType() == material) {
                total += stack.getAmount();
            }
        }
        return total;
    }

    private void removeItems(final Inventory inventory, final Material material, final int amount) {
        int remaining = amount;
        for (int slot = 0; slot < inventory.getSize() && remaining > 0; slot++) {
            final ItemStack stack = inventory.getItem(slot);
            if (stack == null || stack.getType() != material) {
                continue;
            }
            final int removeAmount = Math.min(remaining, stack.getAmount());
            final int left = stack.getAmount() - removeAmount;
            remaining -= removeAmount;
            if (left <= 0) {
                inventory.setItem(slot, null);
            } else {
                stack.setAmount(left);
                inventory.setItem(slot, stack);
            }
        }
    }

    private void giveItem(final Player player, final ItemDefinition item) {
        final ItemStack stack = new ItemStack(item.material(), item.amount());
        final Map<Integer, ItemStack> leftovers = player.getInventory().addItem(stack);
        for (final ItemStack leftover : leftovers.values()) {
            player.getWorld().dropItemNaturally(player.getLocation(), leftover);
        }
    }

    private Component formatItemComponent(final int amount, final Material material, final NamedTextColor color) {
        return Component.text(amount + "x ", color)
                .append(Component.translatable(material.translationKey()).color(color));
    }

    private Component formatItemComponent(final ItemDefinition item, final NamedTextColor color) {
        return formatItemComponent(item.amount(), item.material(), color);
    }

    private Component buildMainButtonLabel(final ShopItem item) {
        return Component.text(item.displayName() + " (", NamedTextColor.WHITE)
                .append(formatItemComponent(item.cost(), NamedTextColor.WHITE))
                .append(Component.text(")", NamedTextColor.WHITE));
    }

    private Dialog createShopDialog() {
        final DialogInstancesProvider provider = DialogInstancesProvider.instance();
        final DialogBase base = provider.dialogBaseBuilder(Component.text(this.dialogTitle))
                .externalTitle(Component.text(this.dialogExternalTitle))
                .body(java.util.List.of(
                        provider.plainMessageDialogBody(Component.text("请选择要购买的商品。"))
                ))
                .canCloseWithEscape(true)
                .build();

        final ActionButton closeButton = provider.actionButtonBuilder(Component.text("关闭菜单"))
                .action(DialogAction.staticAction(ClickEvent.runCommand("/shop close")))
                .build();

        if (this.shopItems.isEmpty()) {
            return Dialog.create(builderFactory -> builderFactory.empty()
                    .base(base)
                    .type(DialogType.notice(closeButton)));
        }

        final List<ActionButton> itemButtons = new ArrayList<>();
        for (final ShopItem item : this.shopItems.values()) {
            final Component tooltip;
            if (item.limit() == null) {
                tooltip = Component.text("收: ", NamedTextColor.GRAY)
                        .append(formatItemComponent(item.cost(), NamedTextColor.GRAY))
                        .append(Component.text(" | 出: ", NamedTextColor.GRAY))
                        .append(formatItemComponent(item.reward(), NamedTextColor.GRAY));
            } else {
                tooltip = Component.text("收: ", NamedTextColor.GRAY)
                        .append(formatItemComponent(item.cost(), NamedTextColor.GRAY))
                        .append(Component.text(" | 出: ", NamedTextColor.GRAY))
                        .append(formatItemComponent(item.reward(), NamedTextColor.GRAY))
                        .append(Component.text(
                                " | 限购: " + item.limit().windowHours() + "小时内最多" + item.limit().maxPurchases() + "个",
                                NamedTextColor.GRAY
                        ));
            }
            final ActionButton button = provider.actionButtonBuilder(buildMainButtonLabel(item))
                    .tooltip(tooltip)
                    .action(DialogAction.staticAction(ClickEvent.runCommand("/shop confirm " + item.id() + " 1")))
                    .build();
            itemButtons.add(button);
        }

        final int columns = Math.min(3, Math.max(1, itemButtons.size()));
        return Dialog.create(builderFactory -> builderFactory.empty()
                .base(base)
                .type(DialogType.multiAction(itemButtons)
                        .columns(columns)
                        .exitAction(closeButton)
                        .build()));
    }

    private Dialog createConfirmDialog(final ShopItem item, final int requestedQuantity) {
        final DialogInstancesProvider provider = DialogInstancesProvider.instance();
        final int quantity = Math.max(1, Math.min(requestedQuantity, MAX_PURCHASE_QUANTITY));

        final List<io.papermc.paper.registry.data.dialog.body.DialogBody> body = new ArrayList<>();
        body.add(provider.plainMessageDialogBody(Component.text("商品: " + item.displayName(), NamedTextColor.GOLD)));
        body.add(provider.plainMessageDialogBody(Component.text("单价消耗: ", NamedTextColor.YELLOW)
                .append(formatItemComponent(item.cost(), NamedTextColor.YELLOW))));
        body.add(provider.plainMessageDialogBody(Component.text("单价获得: ", NamedTextColor.AQUA)
                .append(formatItemComponent(item.reward(), NamedTextColor.AQUA))));
        if (item.limit() != null) {
            body.add(provider.plainMessageDialogBody(Component.text(
                    "限购: " + item.limit().windowHours() + "小时内最多" + item.limit().maxPurchases() + "个",
                    NamedTextColor.GRAY)));
        }
        body.add(provider.plainMessageDialogBody(Component.text("请输入购买数量后点击确认购买。", NamedTextColor.GREEN)));

        final DialogBase base = provider.dialogBaseBuilder(Component.text(item.displayName() + " 购买确认"))
                .externalTitle(Component.text(this.dialogExternalTitle))
                .body(body)
                .inputs(List.of(
                        provider.numberRangeBuilder("qty", Component.text("购买数量"), 1F, (float) MAX_PURCHASE_QUANTITY)
                                .initial((float) quantity)
                                .step(1F)
                                .build()
                ))
                .canCloseWithEscape(true)
                .build();

        final ActionButton confirmButton = provider.actionButtonBuilder(Component.text("确认购买", NamedTextColor.GREEN))
                .tooltip(Component.text("提交购买请求"))
                .action(DialogAction.commandTemplate("/shop buy " + item.id() + " $(qty)"))
                .build();
        return Dialog.create(builderFactory -> builderFactory.empty()
                .base(base)
                .type(DialogType.notice(confirmButton)));
    }

    private Dialog createPurchaseResultDialog(final ShopItem item, final int quantity, final PurchaseOutcome outcome) {
        final DialogInstancesProvider provider = DialogInstancesProvider.instance();
        final int totalCost = item.cost().amount() * quantity;
        final int totalReward = item.reward().amount() * quantity;

        final List<io.papermc.paper.registry.data.dialog.body.DialogBody> body = new ArrayList<>();
        if (outcome.success()) {
            body.add(provider.plainMessageDialogBody(Component.text("购买完成", NamedTextColor.GREEN)));
            body.add(provider.plainMessageDialogBody(Component.text("扣费成功", NamedTextColor.GREEN)));
            body.add(provider.plainMessageDialogBody(Component.text("已扣除: ", NamedTextColor.YELLOW)
                    .append(formatItemComponent(totalCost, item.cost().material(), NamedTextColor.YELLOW))));
            body.add(provider.plainMessageDialogBody(Component.text("已获得: ", NamedTextColor.AQUA)
                    .append(formatItemComponent(totalReward, item.reward().material(), NamedTextColor.AQUA))));
        } else {
            body.add(provider.plainMessageDialogBody(Component.text("购买未完成", NamedTextColor.RED)));
            body.add(provider.plainMessageDialogBody(Component.text("扣费未成功", NamedTextColor.RED)));
        }
        body.add(provider.plainMessageDialogBody(outcome.message()));

        final DialogBase base = provider.dialogBaseBuilder(Component.text(item.displayName() + " 购买结果"))
                .externalTitle(Component.text(this.dialogExternalTitle))
                .body(body)
                .canCloseWithEscape(true)
                .build();

        final ActionButton backButton = provider.actionButtonBuilder(Component.text("返回商店", NamedTextColor.YELLOW))
                .action(DialogAction.staticAction(ClickEvent.runCommand("/shop")))
                .build();
        final ActionButton closeButton = provider.actionButtonBuilder(Component.text("关闭菜单", NamedTextColor.GRAY))
                .action(DialogAction.staticAction(ClickEvent.runCommand("/shop close")))
                .build();

        return Dialog.create(builderFactory -> builderFactory.empty()
                .base(base)
                .type(DialogType.multiAction(List.of(backButton))
                        .columns(1)
                        .exitAction(closeButton)
                        .build()));
    }

    private record ItemDefinition(Material material, int amount) {
    }

    private record PurchaseLimit(long windowHours, int maxPurchases) {
        private long windowMillis() {
            return this.windowHours * 60L * 60L * 1000L;
        }
    }

    private record ShopItem(
            String id,
            String displayName,
            ItemDefinition cost,
            ItemDefinition reward,
            PurchaseLimit limit
    ) {
    }

    private record PurchaseOutcome(boolean success, Component message) {
    }

    private static final class PurchaseHistoryStore {
        private final JavaPlugin plugin;
        private final File file;
        private final YamlConfiguration yaml;

        private PurchaseHistoryStore(final JavaPlugin plugin) {
            this.plugin = plugin;
            this.file = new File(plugin.getDataFolder(), "purchase-history.yml");
            if (!plugin.getDataFolder().exists()) {
                plugin.getDataFolder().mkdirs();
            }
            if (this.file.exists()) {
                this.yaml = YamlConfiguration.loadConfiguration(this.file);
            } else {
                this.yaml = new YamlConfiguration();
                save();
            }
        }

        private synchronized int countPurchasedQuantityWithin(
                final UUID playerId,
                final String itemId,
                final long windowMillis,
                final long now
        ) {
            final String path = buildPath(playerId, itemId);
            final List<String> entries = new ArrayList<>(this.yaml.getStringList(path));
            if (entries.isEmpty()) {
                final List<Long> legacyTimes = this.yaml.getLongList(path);
                for (final long legacyTime : legacyTimes) {
                    entries.add(legacyTime + ":1");
                }
            }
            final long cutoff = now - windowMillis;
            final List<String> kept = new ArrayList<>();
            int totalQuantity = 0;
            for (final String entry : entries) {
                final PurchaseEntry parsed = parseEntry(entry);
                if (parsed == null) {
                    continue;
                }
                if (parsed.timestamp() >= cutoff) {
                    kept.add(entry);
                    totalQuantity += parsed.quantity();
                }
            }
            if (!Objects.equals(kept, entries)) {
                this.yaml.set(path, kept);
                save();
            }
            return totalQuantity;
        }

        private synchronized void recordPurchase(
                final UUID playerId,
                final String itemId,
                final long timestamp,
                final int quantity
        ) {
            final String path = buildPath(playerId, itemId);
            final List<String> entries = new ArrayList<>(this.yaml.getStringList(path));
            entries.add(timestamp + ":" + quantity);
            this.yaml.set(path, entries);
            save();
        }

        private String buildPath(final UUID playerId, final String itemId) {
            return "players." + playerId + "." + itemId;
        }

        private PurchaseEntry parseEntry(final String raw) {
            final String[] split = raw.split(":");
            if (split.length != 2) {
                return null;
            }
            try {
                final long timestamp = Long.parseLong(split[0]);
                final int quantity = Integer.parseInt(split[1]);
                if (quantity <= 0) {
                    return null;
                }
                return new PurchaseEntry(timestamp, quantity);
            } catch (final NumberFormatException ignored) {
                return null;
            }
        }

        private void save() {
            try {
                this.yaml.save(this.file);
            } catch (final IOException exception) {
                this.plugin.getLogger().severe("保存 purchase-history.yml 失败: " + exception.getMessage());
            }
        }

        private record PurchaseEntry(long timestamp, int quantity) {
        }
    }
}
