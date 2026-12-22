import net.runelite.client.config.Config;
import net.runelite.client.config.ConfigGroup;
import net.runelite.client.config.ConfigItem;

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
}
