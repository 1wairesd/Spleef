/**
 * This program is free software; you can redistribute it and/or
 * modify it under the terms of the GNU General Public License
 * as published by the Free Software Foundation; either version 3
 * of the License, or (at your option) any later version.
 */

package spleef.datahandler;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Collection;
import java.util.logging.Level;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.zip.DeflaterOutputStream;
import java.util.zip.InflaterInputStream;

import org.bukkit.GameMode;
import org.bukkit.Location;
import org.bukkit.attribute.Attribute;
import org.bukkit.entity.LivingEntity;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.bukkit.potion.PotionEffect;
import org.bukkit.util.io.BukkitObjectInputStream;
import org.bukkit.util.io.BukkitObjectOutputStream;

import spleef.Spleef;

/**
 * Persists player state to a local SQLite database so that data survives hard
 * server crashes.
 *
 * All writes are executed asynchronously. Reads (crash-recovery on login) happen
 * on the main thread because Bukkit API calls (teleport, setGameMode, etc.) must
 * run there — but the SELECT itself is fast since the table is tiny.
 *
 * Binary blobs (inventory, armor, effects) are compressed with DEFLATE to keep
 * the DB small (~60-70 % size reduction vs raw serialization).
 */
public class PlayerInventoryStore {

    private static final String DB_FILE = "player_snapshots.db";

    private static final String CREATE_TABLE =
            "CREATE TABLE IF NOT EXISTS player_snapshots (" +
            "  player_name TEXT NOT NULL PRIMARY KEY," +
            "  inventory   BLOB," +
            "  armor       BLOB," +
            "  effects     BLOB," +
            "  hunger      INTEGER," +
            "  health      REAL," +
            "  gamemode    TEXT," +
            "  flight      INTEGER," +
            "  xp_level    INTEGER," +
            "  loc_world   TEXT," +
            "  loc_x       REAL," +
            "  loc_y       REAL," +
            "  loc_z       REAL," +
            "  loc_yaw     REAL," +
            "  loc_pitch   REAL" +
            ");";

    private final Spleef plugin;
    private Connection connection;
    /**
     * Single-threaded writer so that snapshot saves and deletes run strictly in
     * submission order. The Bukkit async scheduler may execute tasks out of order
     * on its pool, which let a stale save run after a delete and resurrect a
     * snapshot row (restoring an outdated gamemode/location on the next login).
     */
    private final ExecutorService dbExecutor = Executors.newSingleThreadExecutor(
            task -> {
                Thread t = new Thread(task, "Spleef-Snapshot-Writer");
                t.setDaemon(true);
                return t;
            });

    public PlayerInventoryStore(Spleef plugin) {
        this.plugin = plugin;
        openConnection();
        initTable();
    }

    // -------------------------------------------------------------------------
    // Connection management
    // -------------------------------------------------------------------------

    private void openConnection() {
        try {
            File dbFile = new File(plugin.getDataFolder(), DB_FILE);
            String url = "jdbc:sqlite:" + dbFile.getAbsolutePath();
            connection = DriverManager.getConnection(url);
            try (Statement st = connection.createStatement()) {
                // WAL journal — survives crashes better than DELETE mode
                st.execute("PRAGMA journal_mode=WAL;");
                // NORMAL sync: flushes on checkpoint, not every write — good balance
                st.execute("PRAGMA synchronous=NORMAL;");
                // Keep WAL file small
                st.execute("PRAGMA wal_autocheckpoint=100;");
            }
        } catch (SQLException e) {
            plugin.getLogger().log(Level.SEVERE,
                    "[Spleef] Failed to open SQLite connection for player snapshots", e);
        }
    }

    private void initTable() {
        if (connection == null) return;
        try (Statement st = connection.createStatement()) {
            st.execute(CREATE_TABLE);
        } catch (SQLException e) {
            plugin.getLogger().log(Level.SEVERE,
                    "[Spleef] Failed to create player_snapshots table", e);
        }
    }

    public void close() {
        dbExecutor.shutdown();
        try {
            // Let queued snapshot writes finish before checkpointing and closing.
            dbExecutor.awaitTermination(5, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        if (connection != null) {
            try {
                // Checkpoint WAL before closing so data is in the main DB file
                try (Statement st = connection.createStatement()) {
                    st.execute("PRAGMA wal_checkpoint(TRUNCATE);");
                } catch (SQLException ignored) {}
                connection.close();
            } catch (SQLException ignored) {}
            connection = null;
        }
    }

    // -------------------------------------------------------------------------
    // Public API
    // -------------------------------------------------------------------------

    /**
     * Persist a full snapshot of the player's pre-arena state asynchronously.
     * Must be called AFTER all storePlayerXxx() calls have populated the in-memory maps.
     */
    public void saveSnapshot(Player player,
                             ItemStack[] inventory,
                             ItemStack[] armor,
                             Collection<PotionEffect> effects,
                             int hunger,
                             double health,
                             GameMode gamemode,
                             boolean flight,
                             int xpLevel,
                             Location location) {
        // Serialize on the calling (main) thread before going async,
        // because ItemStack serialization touches Bukkit internals.
        final byte[] invBytes    = serializeItemArray(inventory);
        final byte[] armorBytes  = serializeItemArray(armor);
        final byte[] effectBytes = serializeEffects(effects);
        final String worldName   = (location != null && location.getWorld() != null)
                                   ? location.getWorld().getName() : null;
        final double lx = location != null ? location.getX() : 0;
        final double ly = location != null ? location.getY() : 0;
        final double lz = location != null ? location.getZ() : 0;
        final float  lyaw   = location != null ? location.getYaw()   : 0;
        final float  lpitch = location != null ? location.getPitch() : 0;
        final String gmName = gamemode.name();
        final String pName  = player.getName();

        dbExecutor.execute(() -> {
            if (connection == null) return;
            String sql = "INSERT OR REPLACE INTO player_snapshots " +
                         "(player_name,inventory,armor,effects,hunger,health,gamemode,flight,xp_level," +
                         " loc_world,loc_x,loc_y,loc_z,loc_yaw,loc_pitch) " +
                         "VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?);";
            try (PreparedStatement ps = connection.prepareStatement(sql)) {
                ps.setString(1, pName);
                ps.setBytes(2, invBytes);
                ps.setBytes(3, armorBytes);
                ps.setBytes(4, effectBytes);
                ps.setInt(5, hunger);
                ps.setDouble(6, health);
                ps.setString(7, gmName);
                ps.setInt(8, flight ? 1 : 0);
                ps.setInt(9, xpLevel);
                if (worldName != null) {
                    ps.setString(10, worldName);
                    ps.setDouble(11, lx);
                    ps.setDouble(12, ly);
                    ps.setDouble(13, lz);
                    ps.setFloat(14, lyaw);
                    ps.setFloat(15, lpitch);
                } else {
                    ps.setNull(10, java.sql.Types.VARCHAR);
                    ps.setNull(11, java.sql.Types.REAL);
                    ps.setNull(12, java.sql.Types.REAL);
                    ps.setNull(13, java.sql.Types.REAL);
                    ps.setNull(14, java.sql.Types.REAL);
                    ps.setNull(15, java.sql.Types.REAL);
                }
                ps.executeUpdate();
            } catch (SQLException e) {
                plugin.getLogger().log(Level.WARNING,
                        "[Spleef] Failed to save snapshot for " + pName, e);
            }
        });
    }

    /**
     * Delete the snapshot for a player once their data has been successfully restored.
     * Runs asynchronously — safe to call from the main thread.
     */
    public void deleteSnapshot(String playerName) {
        dbExecutor.execute(() -> {
            if (connection == null) return;
            try (PreparedStatement ps = connection.prepareStatement(
                    "DELETE FROM player_snapshots WHERE player_name = ?;")) {
                ps.setString(1, playerName);
                ps.executeUpdate();
            } catch (SQLException e) {
                plugin.getLogger().log(Level.WARNING,
                        "[Spleef] Failed to delete snapshot for " + playerName, e);
            }
        });
    }

    /**
     * Check whether a crash-recovery snapshot exists for this player.
     * Runs synchronously — only called on login (main thread), table is tiny.
     */
    public boolean hasSnapshot(String playerName) {
        if (connection == null) return false;
        try (PreparedStatement ps = connection.prepareStatement(
                "SELECT 1 FROM player_snapshots WHERE player_name = ? LIMIT 1;")) {
            ps.setString(1, playerName);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next();
            }
        } catch (SQLException e) {
            plugin.getLogger().log(Level.WARNING,
                    "[Spleef] Failed to check snapshot for " + playerName, e);
        }
        return false;
    }

    /**
     * Restore a player's state from the SQLite snapshot (crash-recovery path).
     * Must be called on the main thread (Bukkit API calls).
     * Returns {@code true} if a snapshot was found and applied.
     */
    public boolean restoreFromSnapshot(Player player) {
        if (connection == null) return false;
        String sql = "SELECT inventory,armor,effects,hunger,health,gamemode,flight,xp_level," +
                     " loc_world,loc_x,loc_y,loc_z,loc_yaw,loc_pitch " +
                     "FROM player_snapshots WHERE player_name = ?;";
        try (PreparedStatement ps = connection.prepareStatement(sql)) {
            ps.setString(1, player.getName());
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) return false;

                // Inventory
                ItemStack[] inv = deserializeItemArray(rs.getBytes("inventory"));
                if (inv != null) player.getInventory().setContents(inv);

                // Armor
                ItemStack[] armor = deserializeItemArray(rs.getBytes("armor"));
                if (armor != null) player.getInventory().setArmorContents(armor);

                // Potion effects
                player.getActivePotionEffects()
                      .forEach(e -> player.removePotionEffect(e.getType()));
                Collection<PotionEffect> effects = deserializeEffects(rs.getBytes("effects"));
                if (effects != null) player.addPotionEffects(effects);

                // Hunger
                player.setFoodLevel(rs.getInt("hunger"));

                // Health
                double health = rs.getDouble("health");
                LivingEntity le = player;
                Attribute maxHp = Attribute.valueOf("GENERIC_MAX_HEALTH");
                if (le.getAttribute(maxHp) != null) {
                    le.setHealth(Math.min(le.getAttribute(maxHp).getValue(), health));
                }

                // GameMode — spectator snapshots are never valid lobby state.
                String gm = rs.getString("gamemode");
                GameMode mode = null;
                if (gm != null) {
                    try { mode = GameMode.valueOf(gm); }
                    catch (IllegalArgumentException ignored) {}
                }
                player.setGameMode(mode == null || mode == GameMode.SPECTATOR ? GameMode.SURVIVAL : mode);

                // Flight
                player.setAllowFlight(rs.getInt("flight") == 1);

                // XP level
                player.setLevel(rs.getInt("xp_level"));

                // Location — teleport back to where they were before the arena
                String worldName = rs.getString("loc_world");
                if (worldName != null && plugin.getServer().getWorld(worldName) != null) {
                    Location loc = new Location(
                            plugin.getServer().getWorld(worldName),
                            rs.getDouble("loc_x"),
                            rs.getDouble("loc_y"),
                            rs.getDouble("loc_z"),
                            rs.getFloat("loc_yaw"),
                            rs.getFloat("loc_pitch")
                    );
                    player.teleport(loc);
                }

                player.updateInventory();
                plugin.getLogger().info(
                        "[Spleef] Crash-recovery: restored snapshot for " + player.getName());

                // Delete only after everything is applied successfully
                deleteSnapshot(player.getName());
                return true;
            }
        } catch (SQLException e) {
            plugin.getLogger().log(Level.WARNING,
                    "[Spleef] Failed to restore snapshot for " + player.getName(), e);
        }
        return false;
    }

    // -------------------------------------------------------------------------
    // Serialization helpers — DEFLATE compressed
    // -------------------------------------------------------------------------

    private byte[] serializeItemArray(ItemStack[] items) {
        if (items == null) return null;
        try (ByteArrayOutputStream baos = new ByteArrayOutputStream();
             DeflaterOutputStream deflate = new DeflaterOutputStream(baos);
             BukkitObjectOutputStream boos = new BukkitObjectOutputStream(deflate)) {
            boos.writeInt(items.length);
            for (ItemStack item : items) {
                boos.writeObject(item);
            }
            boos.flush();
            deflate.finish();
            return baos.toByteArray();
        } catch (IOException e) {
            plugin.getLogger().log(Level.WARNING,
                    "[Spleef] Failed to serialize item array", e);
            return null;
        }
    }

    private ItemStack[] deserializeItemArray(byte[] data) {
        if (data == null) return null;
        try (ByteArrayInputStream bais = new ByteArrayInputStream(data);
             InflaterInputStream inflate = new InflaterInputStream(bais);
             BukkitObjectInputStream bois = new BukkitObjectInputStream(inflate)) {
            int length = bois.readInt();
            ItemStack[] items = new ItemStack[length];
            for (int i = 0; i < length; i++) {
                items[i] = (ItemStack) bois.readObject();
            }
            return items;
        } catch (IOException | ClassNotFoundException e) {
            plugin.getLogger().log(Level.WARNING,
                    "[Spleef] Failed to deserialize item array", e);
            return null;
        }
    }

    @SuppressWarnings("unchecked")
    private byte[] serializeEffects(Collection<PotionEffect> effects) {
        if (effects == null) return null;
        try (ByteArrayOutputStream baos = new ByteArrayOutputStream();
             DeflaterOutputStream deflate = new DeflaterOutputStream(baos);
             BukkitObjectOutputStream boos = new BukkitObjectOutputStream(deflate)) {
            boos.writeObject(effects);
            boos.flush();
            deflate.finish();
            return baos.toByteArray();
        } catch (IOException e) {
            plugin.getLogger().log(Level.WARNING,
                    "[Spleef] Failed to serialize potion effects", e);
            return null;
        }
    }

    @SuppressWarnings("unchecked")
    private Collection<PotionEffect> deserializeEffects(byte[] data) {
        if (data == null) return null;
        try (ByteArrayInputStream bais = new ByteArrayInputStream(data);
             InflaterInputStream inflate = new InflaterInputStream(bais);
             BukkitObjectInputStream bois = new BukkitObjectInputStream(inflate)) {
            return (Collection<PotionEffect>) bois.readObject();
        } catch (IOException | ClassNotFoundException e) {
            plugin.getLogger().log(Level.WARNING,
                    "[Spleef] Failed to deserialize potion effects", e);
            return null;
        }
    }
}
