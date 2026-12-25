import com.sun.net.httpserver.*;
import java.net.*; import java.util.concurrent.*;
// 상품/지갑 API 대역. 지정한 시간만큼 기다린 뒤 고정 응답을 돌려준다.
public class Stub {
    static volatile long delay = 100;
    public static void main(String[] a) throws Exception {
        HttpServer s = HttpServer.create(new InetSocketAddress("127.0.0.1", 18090), 2000);
        s.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        s.createContext("/delay/", x -> { delay = Long.parseLong(x.getRequestURI().getPath().substring(7)); send(x, "" + delay); });
        s.createContext("/api/v1/products/internal/list", x -> { x.getRequestBody().readAllBytes(); nap();
            send(x, "[{\"id\":1,\"sellerId\":2,\"name\":\"keyboard\",\"imageUrl\":\"k.png\",\"price\":20000,\"salePrice\":15000,\"stock\":100000,\"state\":\"ON_SALE\"}]"); });
        s.createContext("/api/v1/payments/internal/wallets/", x -> { nap(); send(x, "{\"balance\":0}"); });
        s.start();
    }
    static void nap() { try { Thread.sleep(delay); } catch (InterruptedException e) { throw new RuntimeException(e); } }
    static void send(HttpExchange x, String b) throws java.io.IOException {
        byte[] d = b.getBytes("UTF-8"); x.getResponseHeaders().add("Content-Type", "application/json");
        x.sendResponseHeaders(200, d.length); x.getResponseBody().write(d); x.close(); }
}
