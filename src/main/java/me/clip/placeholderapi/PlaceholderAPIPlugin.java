/*
 * This file is part of PlaceholderAPI
 *
 * PlaceholderAPI
 * Copyright (c) 2015 - 2026 PlaceholderAPI Team
 *
 * PlaceholderAPI free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * PlaceholderAPI is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program. If not, see <http://www.gnu.org/licenses/>.
 */

package me.clip.placeholderapi;

import java.io.File;
import java.text.SimpleDateFormat;
import java.util.Collection;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.CompletableFuture;

import me.clip.placeholderapi.commands.PlaceholderCommandRouter;
import me.clip.placeholderapi.configuration.PlaceholderAPIConfig;
import me.clip.placeholderapi.expansion.PlaceholderExpansion;
import me.clip.placeholderapi.expansion.Version;
import me.clip.placeholderapi.expansion.manager.CloudExpansionManager;
import me.clip.placeholderapi.expansion.manager.LocalExpansionManager;
import me.clip.placeholderapi.listeners.ServerLoadEventListener;
import me.clip.placeholderapi.scheduler.UniversalScheduler;
import me.clip.placeholderapi.scheduler.scheduling.schedulers.TaskScheduler;
import me.clip.placeholderapi.updatechecker.UpdateChecker;
import me.clip.placeholderapi.util.ExpansionSafetyCheck;
import me.clip.placeholderapi.util.Msg;
import net.kyori.adventure.platform.bukkit.BukkitAudiences;
import org.bstats.bukkit.Metrics;
import org.bstats.charts.AdvancedPie;
import org.bstats.charts.SimplePie;
import org.bukkit.Bukkit;
import org.bukkit.command.CommandSender;
import org.bukkit.command.PluginCommand;
import org.bukkit.event.HandlerList;
import org.bukkit.event.Listener;
import org.bukkit.plugin.java.JavaPlugin;
import org.jetbrains.annotations.NotNull;

/**
 * Yes I have a shit load of work to do...
 *
 * @author Ryan McCarthy
 */
public final class PlaceholderAPIPlugin extends JavaPlugin {

    @NotNull
    private static final Version VERSION;
    private static PlaceholderAPIPlugin instance;

    static {
        final String version = ServerVersionResolver.resolve(
                Bukkit.getServer().getBukkitVersion()).getLegacyVersion();

        boolean isSpigot;
        try {
            Class.forName("org.spigotmc.SpigotConfig");
            isSpigot = true;
        } catch (final ExceptionInInitializerError | ClassNotFoundException ignored) {
            isSpigot = false;
        }

        VERSION = new Version(version, isSpigot);
    }

    @NotNull
    private final PlaceholderAPIConfig config = new PlaceholderAPIConfig(this);

    @NotNull
    private final LocalExpansionManager localExpansionManager = new LocalExpansionManager(this);
    @NotNull
    private final CloudExpansionManager cloudExpansionManager = new CloudExpansionManager(this);
    @NotNull
    private final TaskScheduler scheduler = UniversalScheduler.getScheduler(this);

    private final ExpansionSafetyCheck expansionSafetyCheck = new ExpansionSafetyCheck(this);

    private BukkitAudiences adventure;


    /**
     * Gets the static instance of the main class for PlaceholderAPI. This class is not the actual API
     * class, this is the main class that extends JavaPlugin. For most API methods, use static methods
     * available from the class: {@link PlaceholderAPI}
     *
     * @return PlaceholderAPIPlugin instance
     */
    @NotNull
    public static PlaceholderAPIPlugin getInstance() {
        return instance;
    }

    /**
     * Get the configurable {@linkplain String} value that should be returned when a boolean is true
     *
     * @return string value of true
     */
    @NotNull
    public static String booleanTrue() {
        return getInstance().getPlaceholderAPIConfig().booleanTrue();
    }

    /**
     * Get the configurable {@linkplain String} value that should be returned when a boolean is false
     *
     * @return string value of false
     */
    @NotNull
    public static String booleanFalse() {
        return getInstance().getPlaceholderAPIConfig().booleanFalse();
    }

    /**
     * Get the configurable {@linkplain SimpleDateFormat} object that is used to parse time for
     * generic time based placeholders
     *
     * @return date format
     */
    @NotNull
    public static SimpleDateFormat getDateFormat() {
        try {
            return new SimpleDateFormat(getInstance().getPlaceholderAPIConfig().dateFormat());
        } catch (final IllegalArgumentException ex) {
            Msg.warn("Configured date format ('%s') is invalid! Defaulting to 'MM/dd/yy HH:mm:ss'",
                    ex, getInstance().getPlaceholderAPIConfig().dateFormat());
            return new SimpleDateFormat("MM/dd/yy HH:mm:ss");
        }
    }

    @Deprecated
    public static Version getServerVersion() {
        return VERSION;
    }

    @Override
    public void onLoad() {
        saveDefaultConfig();
        instance = this;
    }

    @Override
    public void onEnable() {
        setupCommand();
        setupMetrics();
        setupExpansions();

        adventure = BukkitAudiences.create(this);

        if (config.checkUpdates()) {
            new UpdateChecker(this).fetch();
        }
    }

    @Override
    public void onDisable() {
        expansionSafetyCheck.close();
        getCloudExpansionManager().kill();
        getLocalExpansionManager().kill();

        HandlerList.unregisterAll(this);

        scheduler.cancelTasks(this);

        adventure.close();
        adventure = null;

        instance = null;
    }

    public void reloadWithSafetyCheck(@NotNull final CommandSender sender) {
        expansionSafetyCheck.reload(sender);
    }

    public CompletableFuture<Boolean> verifyExpansionFiles(@NotNull final Collection<File> files) {
        return expansionSafetyCheck.verifyFiles(files);
    }

    public CompletableFuture<ExpansionSafetyCheck.Verification> verifyExpansionFilesDetailed(
            @NotNull final Collection<File> files) {
        return expansionSafetyCheck.verifyFilesDetailed(files);
    }

    public CompletableFuture<ExpansionSafetyCheck.Verification> verifyExpansionDirectory() {
        return expansionSafetyCheck.verifyDirectory();
    }

    public CompletableFuture<ExpansionSafetyCheck.Verification> verifyExpansionDirectoryForReload() {
        return expansionSafetyCheck.verifyDirectory();
    }

    public void reloadConf(@NotNull final CommandSender sender) {
        reloadConf(sender, true, null);
    }

    public void reloadConf(@NotNull final CommandSender sender, final boolean readConfig,
                           final ExpansionSafetyCheck.Verification verification) {
        getLocalExpansionManager().kill();

        if (readConfig) {
            reloadConfig();
        }

        if (verification == null) {
            getLocalExpansionManager().load(sender);
        } else {
            getLocalExpansionManager().load(sender, verification);
        }

        if (config.isCloudEnabled()) {
            getCloudExpansionManager().load();
        } else {
            getCloudExpansionManager().kill();
        }
    }

    public void loadExpansionsOnStartup() {
        getLocalExpansionManager().load(Bukkit.getConsoleSender(), () -> {
            if (isEnabled() && config.isCloudEnabled()) {
                getCloudExpansionManager().load();
            }
        });
    }

    @NotNull
    public LocalExpansionManager getLocalExpansionManager() {
        return localExpansionManager;
    }

    @NotNull
    public CloudExpansionManager getCloudExpansionManager() {
        return cloudExpansionManager;
    }

    @NotNull
    public BukkitAudiences getAdventure() {
        if (adventure == null) {
            throw new IllegalStateException("Tried to access Adventure when the plugin was disabled!");
        }

        return adventure;
    }

    @NotNull
    public TaskScheduler getScheduler() {
        return scheduler;
    }

    /**
     * Obtain the configuration class for PlaceholderAPI.
     *
     * @return PlaceholderAPIConfig instance
     */
    @NotNull
    public PlaceholderAPIConfig getPlaceholderAPIConfig() {
        return config;
    }

    private void setupCommand() {
        final PluginCommand pluginCommand = getCommand("placeholderapi");
        if (pluginCommand == null) {
            return;
        }

        final PlaceholderCommandRouter router = new PlaceholderCommandRouter(this);
        pluginCommand.setExecutor(router);
        pluginCommand.setTabCompleter(router);
    }

    private void setupMetrics() {
        final Metrics metrics = new Metrics(this, 438);
        metrics.addCustomChart(new SimplePie("using_expansion_cloud",
                () -> getPlaceholderAPIConfig().isCloudEnabled() ? "yes" : "no"));

        metrics.addCustomChart(new SimplePie("using_spigot", () -> getServerVersion().isSpigot() ? "yes" : "no"));

        metrics.addCustomChart(new AdvancedPie("expansions_used", () -> {
            final Map<String, Integer> values = new HashMap<>();

            for (final PlaceholderExpansion expansion : getLocalExpansionManager().getExpansions()) {
                values.put(expansion.getRequiredPlugin() == null ? expansion.getIdentifier()
                        : expansion.getRequiredPlugin(), 1);
            }

            return values;
        }));
    }

    private void setupExpansions() {
        Bukkit.getPluginManager().registerEvents(getLocalExpansionManager(), this);

        try {
            Class.forName("org.bukkit.event.server.ServerLoadEvent");
            new ServerLoadEventListener(this);
        } catch (final ClassNotFoundException ignored) {
            scheduler.runTaskLater(this::loadExpansionsOnStartup, 1);
        }
    }

}
