import java.net.HttpURLConnection;
import java.net.URL;

public class NetProbe {
    public static void main(String[] a) throws Exception {
        for (String target : new String[] {"https://e-hentai.org/", "https://exhentai.org/api.php"}) {
            long t0 = System.currentTimeMillis();
            try {
                HttpURLConnection c = (HttpURLConnection) new URL(target).openConnection();
                c.setConnectTimeout(12000);
                c.setReadTimeout(12000);
                System.out.println(target + " -> code=" + c.getResponseCode() + " ms=" + (System.currentTimeMillis() - t0));
            } catch (Exception e) {
                System.out.println(target + " -> ERR " + e + " ms=" + (System.currentTimeMillis() - t0));
            }
        }
    }
}
