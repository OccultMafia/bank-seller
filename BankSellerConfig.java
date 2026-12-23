import net.runelite.client.config.Config;
import net.runelite.client.config.ConfigGroup;
import net.runelite.client.config.ConfigItem;
import org.pureapps.api.ui.plugins.ShowIf;

@ConfigGroup("bankseller")
public interface BankSellerConfig extends Config {

    @ConfigItem(
            keyName = "keepItems",
            name = "Keep items",
            description = "Comma-separated item names never to sell. * wildcards allowed, e.g. \"*pickaxe, Lobster\".",
            position = 0)
    default String keepItems() {
        return "";
    }

    @ConfigItem(
            keyName = "maxValue",
            name = "Keep items worth over (gp)",
            description = "Never sell an item whose GE price (each) is above this. 0 sells everything tradeable.",
            position = 1)
    default int maxValue() {
        return 0;
    }

    @ConfigItem(
            keyName = "stuckMinutes",
            name = "Abort stuck offers after (min)",
            description = "Cancel a 1gp offer that hasn't finished after this many minutes and skip that item. 0 never cancels.",
            position = 2)
    default int stuckMinutes() {
        return 3;
    }

    @ConfigItem(
            keyName = "dropCheap",
            name = "Drop cheap items",
            description = "Drop items instead of selling them when the whole stack carried is worth less than the value below (GE price).",
            position = 3)
    default boolean dropCheap() {
        return false;
    }

    @ShowIf(key = "dropCheap", value = "true")
    @ConfigItem(
            keyName = "dropBelow",
            name = "Drop stacks worth under (gp)",
            description = "A carried stack (noted and unnoted together) worth less than this in total is dropped, not sold.",
            position = 4)
    default int dropBelow() {
        return 1000;
    }
}
