package vn.bigcity.http;

import java.io.IOException;
import java.security.GeneralSecurityException;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;

/** Bảng định tuyến API: (phương thức, đường dẫn) → xử lý. */
public final class Router {
    @FunctionalInterface
    public interface Route {
        void handle(Exchange exchange) throws IOException, GeneralSecurityException;
    }

    private final Map<String, Map<String, Route>> routes = new HashMap<>();

    public Router get(String path, Route route) { return add("GET", path, route); }

    public Router post(String path, Route route) { return add("POST", path, route); }

    private Router add(String method, String path, Route route) {
        routes.computeIfAbsent(path, key -> new HashMap<>()).put(method, route);
        return this;
    }

    /** Trả về null nếu không có đường dẫn; ném 405 nếu sai phương thức. */
    Route find(Exchange exchange) throws IOException {
        Map<String, Route> methods = routes.get(exchange.path());
        if (methods == null) return null;
        Route route = methods.get(exchange.method());
        if (route == null) {
            Set<String> allowed = new LinkedHashSet<>(methods.keySet());
            exchange.raw().getResponseHeaders().set("Allow", String.join(", ", allowed));
            return ex -> ex.error(405, "Phương thức không được hỗ trợ.");
        }
        return route;
    }
}
