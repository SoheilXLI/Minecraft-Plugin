package ir.soheil.ah;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.function.Consumer;
import org.bukkit.Bukkit;

final class Api {
    record Reply(int status, JsonObject body) {
        boolean ok() {
            return status == 200;
        }

        boolean rejected() {
            return status == 400 || status == 409 || status == 422;
        }

        String error() {
            if (body.has("detail") && body.get("detail").isJsonPrimitive()) {
                return body.get("detail").getAsString();
            }
            return "unavailable";
        }
    }

    private final AuctionPlugin plugin;
    private final String url;
    private final String key;
    private final HttpClient client = HttpClient.newBuilder()
            .version(HttpClient.Version.HTTP_1_1)
            .connectTimeout(Duration.ofSeconds(5))
            .build();

    Api(AuctionPlugin plugin, String url, String key) {
        this.plugin = plugin;
        this.url = url.replaceAll("/+$", "");
        this.key = key;
    }

    void get(String path, Consumer<Reply> done) {
        send(request(path).GET().build(), done);
    }

    void post(String path, JsonObject body, Consumer<Reply> done) {
        send(request(path)
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body.toString()))
                .build(), done);
    }

    private HttpRequest.Builder request(String path) {
        return HttpRequest.newBuilder(URI.create(url + path))
                .timeout(Duration.ofSeconds(10))
                .header("X-API-Key", key);
    }

    private void send(HttpRequest request, Consumer<Reply> done) {
        client.sendAsync(request, HttpResponse.BodyHandlers.ofString())
                .handle((response, error) -> {
                    if (error != null) {
                        plugin.getLogger().warning("Cannot reach backend at " + url + ": " + error.getMessage());
                        return new Reply(0, new JsonObject());
                    }
                    if (response.statusCode() != 200) {
                        plugin.getLogger().warning("Backend answered " + response.statusCode() + " for "
                                + request.uri().getPath() + ": " + response.body());
                    }
                    try {
                        return new Reply(response.statusCode(), JsonParser.parseString(response.body()).getAsJsonObject());
                    } catch (RuntimeException invalid) {
                        return new Reply(0, new JsonObject());
                    }
                })
                .thenAccept(reply -> {
                    if (plugin.isEnabled()) {
                        Bukkit.getScheduler().runTask(plugin, () -> done.accept(reply));
                    }
                });
    }
}
