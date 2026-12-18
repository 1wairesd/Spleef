/**
 * This program is free software; you can redistribute it and/or
 * modify it under the terms of the GNU General Public License
 * as published by the Free Software Foundation; either version 3
 * of the License, or (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program; if not, write to the Free Software
 * Foundation, Inc., 51 Franklin Street, Fifth Floor, Boston, MA  02110-1301, USA.
 *
 */

package spleef.datahandler;

import java.io.File;
import java.io.IOException;
import java.util.Collection;
import java.util.HashMap;
import java.util.Map;
import org.bukkit.Bukkit;
import org.bukkit.GameMode;
import org.bukkit.Location;
import org.bukkit.OfflinePlayer;
import org.bukkit.attribute.Attribute;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.file.FileConfiguration;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.LivingEntity;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.PlayerInventory;
import org.bukkit.potion.PotionEffect;

import spleef.Spleef;

public class PlayerDataStore {

    private Map<String, ItemStack[]> plinv = new HashMap<>();
    private Map<String, ItemStack[]> plarmor = new HashMap<>();
    private Map<String, Collection<PotionEffect>> pleffects = new HashMap<>();
    private Map<String, Location> plloc = new HashMap<>();
    private Map<String, Integer> plhunger = new HashMap<>();
    private Map<String, GameMode> plgamemode = new HashMap<>();
    private Map<String, Integer> pllevel = new HashMap<>();
    private Map<String, Double> plhealth = new HashMap<>();
    private Map<String, Boolean> plflight = new HashMap<>();
    private File file;
    private final Spleef plugin;
    private FileConfiguration cachedConfig;
    private boolean configDirty = false;

    /** SQLite-backed persistent snapshot store — survives hard crashes. */
    private final PlayerInventoryStore inventoryStore;

    public PlayerDataStore(Spleef plugin) {
        this.plugin = plugin;
        file = new File(plugin.getDataFolder(), "players.yml");
        if (!file.exists()) {
            try {
                file.createNewFile();
            } catch (IOException e) {
                e.printStackTrace();
            }
        }
        cachedConfig = YamlConfiguration.loadConfiguration(file);
        inventoryStore = new PlayerInventoryStore(plugin);
    }

    /** Returns the underlying SQLite snapshot store. */
    public PlayerInventoryStore getInventoryStore() {
        return inventoryStore;
    }

    /** Close the SQLite connection — call from onDisable. */
    public void close() {
        inventoryStore.close();
    }

    private FileConfiguration getConfig() {
        return cachedConfig;
    }

    private void saveConfigAsync() {
        if (configDirty) return;
        configDirty = true;
        Bukkit.getScheduler().runTaskAsynchronously(plugin, () -> {
            try {
                cachedConfig.save(file);
            } catch (IOException e) {
                e.printStackTrace();
            } finally {
                configDirty = false;
            }
        });
    }

    public void storePlayerInventory(Player player) {
        PlayerInventory pinv = player.getInventory();
        plinv.put(player.getName(), pinv.getContents());
        pinv.clear();
    }

    public void storePlayerFlight(Player player) {
        plflight.put(player.getName(), player.getAllowFlight());
    }

    public void storePlayerArmor(Player player) {
        PlayerInventory pinv = player.getInventory();
        plarmor.put(player.getName(), pinv.getArmorContents());
        pinv.setArmorContents(null);
    }

    public void storePlayerPotionEffects(Player player) {
        Collection<PotionEffect> peff = player.getActivePotionEffects();
        pleffects.put(player.getName(), peff);
        for (PotionEffect peffect : peff) {
            player.removePotionEffect(peffect.getType());
        }
    }

    public void storePlayerLocation(Player player) {
        plloc.put(player.getName(), player.getLocation());
    }

    public void storePlayerHunger(Player player) {
        plhunger.put(player.getName(), player.getFoodLevel());
        if (plugin.getConfig().getBoolean("onjoin.fillhunger")) {
            player.setFoodLevel(20);
        }
    }

    public void storePlayerGameMode(Player player) {
        GameMode gm = player.getGameMode();
        // Never carry spectator mode out of an arena session: restoring it leaves the
        // player stuck in gm3 in the minigame lobby. Store survival instead.
        plgamemode.put(player.getName(), gm == GameMode.SPECTATOR ? GameMode.SURVIVAL : gm);
        player.setGameMode(getGameMode());
    }

    public void storePlayerLevel(Player player) {
        pllevel.put(player.getName(), player.getLevel());
        player.setLevel(0);
    }

    public void storePlayerHealth(Player player) {
        LivingEntity le = (LivingEntity) player;
        plhealth.put(player.getName(), le.getHealth());
        if (plugin.getConfig().getBoolean("onjoin.fillhealth")) {
            Attribute maxHealthAttr = Attribute.valueOf("GENERIC_MAX_HEALTH");
            if (le.getAttribute(maxHealthAttr) != null) {
                le.setHealth(le.getAttribute(maxHealthAttr).getValue());
            }
        }
    }

    /**
     * Persist a full snapshot to SQLite after all individual storePlayerXxx() calls
     * have been made. This ensures crash-safety — if the server dies before restore,
     * the data can be recovered on the player's next login.
     *
     * Must be called AFTER storePlayerInventory, storePlayerArmor, storePlayerPotionEffects,
     * storePlayerHunger, storePlayerHealth, storePlayerGameMode, storePlayerFlight,
     * storePlayerLevel, and storePlayerLocation.
     */
    public void persistSnapshot(Player player) {
        inventoryStore.saveSnapshot(
                player,
                plinv.get(player.getName()),
                plarmor.get(player.getName()),
                pleffects.get(player.getName()),
                plhunger.getOrDefault(player.getName(), 20),
                plhealth.getOrDefault(player.getName(), 20.0),
                plgamemode.getOrDefault(player.getName(), GameMode.SURVIVAL),
                plflight.getOrDefault(player.getName(), false),
                pllevel.getOrDefault(player.getName(), 0),
                plloc.get(player.getName())
        );
    }

    public void restorePlayerInventory(Player player) {
        player.getInventory().setContents(plinv.remove(player.getName()));
    }

    public void restorePlayerArmor(Player player) {
        player.getInventory().setArmorContents(plarmor.remove(player.getName()));
    }

    public void restorePlayerPotionEffects(Player player) {
        Collection<PotionEffect> effects = pleffects.remove(player.getName());
        if (effects != null) {
            player.addPotionEffects(effects);
        }
    }

    public void restorePlayerLocation(Player player) {
        player.teleport(plloc.remove(player.getName()));
    }

    public void restorePlayerFlight(Player player) {
        Boolean flight = plflight.remove(player.getName());
        player.setAllowFlight(flight != null && flight);
    }

    public void clearPlayerLocation(Player player) {
        plloc.remove(player.getName());
    }

    public void restorePlayerHunger(Player player) {
        Integer hunger = plhunger.remove(player.getName());
        if (hunger != null) {
            player.setFoodLevel(hunger);
        }
    }

    public void restorePlayerGameMode(Player player) {
        GameMode gm = plgamemode.remove(player.getName());
        if (gm != null) {
            // Spectator is never valid lobby state — fall back to survival.
            player.setGameMode(gm == GameMode.SPECTATOR ? GameMode.SURVIVAL : gm);
        }
    }

    public void restorePlayerLevel(Player player) {
        Integer level = pllevel.remove(player.getName());
        if (level != null) {
            player.setLevel(level);
        }
    }

    public void restorePlayerHealth(Player player) {
        Double health = plhealth.remove(player.getName());
        if (health == null) return;
        LivingEntity le = (LivingEntity) player;
        Attribute maxHealthAttr = Attribute.valueOf("GENERIC_MAX_HEALTH");
        if (le.getAttribute(maxHealthAttr) != null) {
            le.setHealth(Math.min(le.getAttribute(maxHealthAttr).getValue(), health));
        }
    }

    /**
     * Delete the SQLite snapshot once all in-memory data has been successfully restored.
     * Call this after all restorePlayerXxx() calls complete.
     */
    public void clearSnapshot(Player player) {
        inventoryStore.deleteSnapshot(player.getName());
    }

    /**
     * Crash-recovery: if a player logs in and has a SQLite snapshot (meaning the server
     * crashed while they were in an arena), restore their state immediately.
     * Returns true if a snapshot was found and applied.
     */
    public boolean recoverFromCrash(Player player) {
        return inventoryStore.restoreFromSnapshot(player);
    }

    /** Returns true if a crash-recovery snapshot exists for this player. */
    public boolean hasCrashSnapshot(String playerName) {
        return inventoryStore.hasSnapshot(playerName);
    }

    public void saveDoubleJumpsToFile(OfflinePlayer player, int amount) {
        String uuid = plugin.useUuid() ? player.getUniqueId().toString() : player.getName();
        saveConfigFile(uuid, ".doublejumps", amount);
    }

    public void setWinStreak(OfflinePlayer player, int amount) {
        String uuid = plugin.useUuid() ? player.getUniqueId().toString() : player.getName();
        saveConfigFile(uuid, ".winstreak", amount);
    }

    private void saveConfigFile(String uuid, String path, int amount) {
        if (amount == 0) {
            cachedConfig.set(uuid + path, null);
            ConfigurationSection section = cachedConfig.getConfigurationSection(uuid);
            if (section != null && section.getKeys(false).isEmpty()) {
                cachedConfig.set(uuid, null);
            }
        } else {
            cachedConfig.set(uuid + path, amount);
        }
        saveConfigAsync();
    }

    public int getDoubleJumpsFromFile(OfflinePlayer player) {
        String uuid = plugin.useUuid() ? player.getUniqueId().toString() : player.getName();
        return getDoubleJumpsFromFile(uuid);
    }

    public int getDoubleJumpsFromFile(String name) {
        return cachedConfig.getInt(name + ".doublejumps", 0);
    }

    public int getWinStreak(OfflinePlayer player) {
        String uuid = plugin.useUuid() ? player.getUniqueId().toString() : player.getName();
        return getWinStreakFromFile(uuid);
    }

    private int getWinStreakFromFile(String name) {
        return cachedConfig.getInt(name + ".winstreak", 0);
    }

    public boolean hasStoredDoubleJumps(Player player) {
        return getDoubleJumpsFromFile(player) > 0;
    }

    private GameMode getGameMode() {
        String gamemode = "SURVIVAL";
        /*String gamemode = plugin.getConfig().getString("gamemode", "SURVIVAL");
		if (!gamemode.equalsIgnoreCase("ADVENTURE")) {
			gamemode = "SURVIVAL";
		}*/
        return GameMode.valueOf(gamemode.toUpperCase());
    }
}
