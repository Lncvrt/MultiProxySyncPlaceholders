package xyz.lncvrt.multiProxySyncPlaceholders;

import me.clip.placeholderapi.expansion.PlaceholderExpansion;
import org.bukkit.Bukkit;
import org.bukkit.OfflinePlayer;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.plugin.Plugin;
import redis.clients.jedis.Jedis;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Standalone PlaceholderAPI expansion that reads the MultiProxySync Redis data directly.
 * No plugin.yml or Bukkit plugin is involved: drop the jar into
 * plugins/PlaceholderAPI/expansions/ and it is loaded by PlaceholderAPI.
 *
 * Connection settings live in plugins/PlaceholderAPI/multiproxysync.yml (created on first load).
 * Restart the server after changing it, since the Redis pool is created once.
 *
 * Placeholders (identifier "multiproxysync"):
 *   %multiproxysync_global_player_count%     unique players across all active proxies
 *   %multiproxysync_proxy_count%             number of active proxies
 *   %multiproxysync_proxies%                 comma-separated active proxy names
 *   %multiproxysync_server_<backend>%        players on a backend server (all proxies)
 *   %multiproxysync_proxy_<proxy>_count%     players connected through one proxy
 *   %multiproxysync_player_server%           backend server the requesting player is on
 *   %multiproxysync_player_proxy%            proxy holding the requesting player's session
 */
public final class MultiProxySyncPlaceholders extends PlaceholderExpansion {

    // Keys written by MultiProxySync (see RedisManager in the MultiProxySync plugin).
    private static final String PROXY_LIST_KEY = "multiproxysync:proxyList";
    private static final String SESSION_KEY_PREFIX = "multiproxysync:session:";
    private static final long PROXY_HEARTBEAT_TIMEOUT_MILLIS = 30_000L;

    // Results are cached briefly: PlaceholderAPI can evaluate the same placeholder many
    // times per tick (scoreboards, tab lists), and each evaluation costs several Redis calls.
    private static final long CACHE_TTL_MILLIS = 2_000L;

    private static final String CONFIG_FILE_NAME = "multiproxysync.yml";
    private static final String DEFAULT_CONFIG = """
            # MultiProxySyncPlaceholders settings.
            # Must point at the same Redis server that MultiProxySync uses.
            redis:
              host: 127.0.0.1
              port: 6379
              # Leave empty if Redis has no password.
              password: TestPassword
            """;

    private final Map<String, CachedValue> cache = new ConcurrentHashMap<>();

    @Override
    public String getIdentifier() {
        return "multiproxysync";
    }

    @Override
    public String getAuthor() {
        return "Lncvrt";
    }

    @Override
    public String getVersion() {
        return "1.0.0";
    }

    @Override
    public boolean canRegister() {
        return true;
    }

    /**
     * Must be false: with true, PlaceholderAPI keeps the old instance registered across
     * /papi reload and the reloaded jar fails with "Identifier is already in use".
     */
    @Override
    public boolean persist() {
        return false;
    }


    @Override
    public String onRequest(OfflinePlayer player, String params) {
        if (params == null || params.isEmpty()) {
            return null;
        }

        CachedValue cached = cache.get(params);
        long now = System.currentTimeMillis();
        if (cached != null && now - cached.timestamp < CACHE_TTL_MILLIS) {
            return cached.value;
        }

        String value;
        try {
            value = resolve(player, params);
        } catch (Exception e) {
            // Redis unreachable or misconfigured: return a neutral value instead of breaking scoreboards.
            return "?";
        }

        if (value != null) {
            cache.put(params, new CachedValue(value, now));
        }
        return value;
    }

    private String resolve(OfflinePlayer player, String params) {
        switch (params) {
            case "global_player_count":
                return String.valueOf(globalPlayerCount());
            case "proxy_count":
                return String.valueOf(activeProxies().size());
            case "proxies":
                return String.join(", ", activeProxies());
            case "player_server":
                return player == null ? "" : playerServer(player.getUniqueId());
            case "player_proxy":
                return player == null ? "" : playerProxy(player.getUniqueId());
            default:
                break;
        }

        if (params.startsWith("server_")) {
            return String.valueOf(playersOnServer(params.substring("server_".length())));
        }

        if (params.startsWith("proxy_") && params.endsWith("_count")) {
            String proxy = params.substring("proxy_".length(), params.length() - "_count".length());
            return String.valueOf(playersOnProxy(proxy));
        }

        return null;
    }

    // ---- Redis queries, mirroring MultiProxySync's RedisManager ----

    /** Active proxies = members of the heartbeat sorted set newer than now - 30s. */
    private List<String> activeProxies() {
        try (Jedis rs = get()) {
            long activeSince = redisTimeMillis(rs) - PROXY_HEARTBEAT_TIMEOUT_MILLIS;
            List<String> proxies = new ArrayList<>(
                    rs.zrangeByScore(PROXY_LIST_KEY, activeSince, Double.POSITIVE_INFINITY)
            );
            Collections.sort(proxies);
            return proxies;
        }
    }

    /** Same as MultiProxySync's player count: union of each active proxy's PlayerList. */
    private int globalPlayerCount() {
        Set<String> all = new HashSet<>();
        try (Jedis rs = get()) {
            for (String proxy : activeProxies()) {
                all.addAll(rs.smembers(proxy + ":PlayerList"));
            }
        }
        return all.size();
    }

    /** Matches RedisManager.countPlayersOnServer: values of each proxy's PlayerServers hash. */
    private long playersOnServer(String backendServer) {
        long total = 0;
        try (Jedis rs = get()) {
            for (String proxy : activeProxies()) {
                for (String value : rs.hvals(proxy + ":PlayerServers")) {
                    if (backendServer.equalsIgnoreCase(value)) {
                        total++;
                    }
                }
            }
        }
        return total;
    }

    /** Players connected through a single proxy (its PlayerList set). */
    private long playersOnProxy(String proxy) {
        try (Jedis rs = get()) {
            return rs.scard(proxy + ":PlayerList");
        }
    }

    /** Looks the player up in each active proxy's PlayerServers hash. */
    private String playerServer(UUID uuid) {
        String field = uuid.toString();
        try (Jedis rs = get()) {
            for (String proxy : activeProxies()) {
                String server = rs.hget(proxy + ":PlayerServers", field);
                if (server != null) {
                    return server;
                }
            }
        }
        return "";
    }

    /** Proxy holding the player's session key (set by MultiProxySync on login). */
    private String playerProxy(UUID uuid) {
        try (Jedis rs = get()) {
            String proxy = rs.get(SESSION_KEY_PREFIX + uuid);
            return proxy == null ? "" : proxy;
        }
    }

    private long redisTimeMillis(Jedis rs) {
        List<String> time = rs.time();
        long seconds = Long.parseLong(time.get(0));
        long microseconds = Long.parseLong(time.get(1));
        return seconds * 1_000L + microseconds / 1_000L;
    }

    /**
     * Opens a short-lived connection. Callers must close it (try-with-resources).
     * No long-lived pool is kept, so nothing leaks when PlaceholderAPI unloads the expansion.
     */
    private static Jedis get() {
        YamlConfiguration config = loadConfig();
        String host = config.getString("redis.host", "127.0.0.1");
        int port = config.getInt("redis.port", 6379);
        String password = config.getString("redis.password", "");

        Jedis jedis = new Jedis(host, port, 2000);
        try {
            if (password != null && !password.isEmpty()) {
                jedis.auth(password);
            }
            return jedis;
        } catch (RuntimeException e) {
            jedis.close();
            throw e;
        }
    }

    /**
     * Loads plugins/PlaceholderAPI/multiproxysync.yml, creating it with defaults if missing.
     */
    private static YamlConfiguration loadConfig() {
        File dataFolder = null;
        Plugin papi = Bukkit.getPluginManager().getPlugin("PlaceholderAPI");
        if (papi != null) {
            dataFolder = papi.getDataFolder();
        }
        if (dataFolder == null) {
            dataFolder = new File("plugins/PlaceholderAPI");
        }

        File file = new File(dataFolder, CONFIG_FILE_NAME);
        if (!file.exists()) {
            try {
                dataFolder.mkdirs();
                Files.writeString(file.toPath(), DEFAULT_CONFIG);
            } catch (IOException e) {
                Bukkit.getLogger().warning("[MultiProxySyncPlaceholders] Could not create " + file + ": " + e.getMessage());
            }
        }

        return YamlConfiguration.loadConfiguration(file);
    }

    private record CachedValue(String value, long timestamp) {
    }
}
