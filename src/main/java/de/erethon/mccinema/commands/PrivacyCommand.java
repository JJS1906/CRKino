package de.erethon.mccinema.commands;

import de.erethon.mccinema.MCCinema;
import de.erethon.mccinema.screen.Screen;
import net.kyori.adventure.text.minimessage.MiniMessage;
import org.bukkit.command.CommandSender;

/** CRKino: Saal privat/öffentlich schalten. */
public class PrivacyCommand {

    private static final MiniMessage MM = MiniMessage.miniMessage();
    private final MCCinema plugin = MCCinema.getInstance();

    public void setPrivate(CommandSender sender, Screen screen, String permission) {
        String perm = permission.contains(".") ? permission : "crkino.saal." + permission.toLowerCase();
        screen.setViewPermission(perm);
        plugin.getScreenManager().saveScreens();
        sender.sendMessage(MM.deserialize("<green>Saal <white>" + MM.escapeTags(screen.getName())
            + "</white> ist jetzt <gold>privat</gold>. Bild, Ton und Titel nur mit Berechtigung <white>"
            + MM.escapeTags(perm) + "</white>."));
    }

    public void setPublic(CommandSender sender, Screen screen) {
        screen.setViewPermission(null);
        plugin.getScreenManager().saveScreens();
        sender.sendMessage(MM.deserialize("<green>Saal <white>" + MM.escapeTags(screen.getName())
            + "</white> ist jetzt <aqua>öffentlich</aqua>."));
    }

    public void show(CommandSender sender, Screen screen) {
        sender.sendMessage(MM.deserialize(screen.isPrivate()
            ? "<gray>Saal <white>" + MM.escapeTags(screen.getName()) + "</white>: <gold>privat</gold> (<white>"
              + MM.escapeTags(screen.getViewPermission()) + "</white>)"
            : "<gray>Saal <white>" + MM.escapeTags(screen.getName()) + "</white>: <aqua>öffentlich</aqua>"));
    }
}
