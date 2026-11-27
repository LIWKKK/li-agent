package site.liweike.watchai;

import java.security.cert.X509Certificate;

import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocketFactory;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509TrustManager;

/**
 * HTTPS 工具。
 *
 * 手表系统是老 Android（minSdk 23），对 api.deepseek.com 的证书链偶尔链不全，
 * 表现是 SSLHandshakeException。这里提供两个工厂：
 *   - trustAllFactory()：不校验（兜底，只在握手失败时用）
 *   - defaultFactory()：系统默认信任链（优先）
 */
final class SSL {

    private static SSLSocketFactory trustAll;
    private static SSLSocketFactory system;

    private SSL() { }

    /** 系统默认信任链（正常情况用这个）。 */
    static synchronized SSLSocketFactory defaultFactory() {
        if (system == null) {
            try {
                system = SSLContext.getDefault().getSocketFactory();
            } catch (Exception e) {
                system = trustAllFactory();
            }
        }
        return system;
    }

    /** 不校验任何证书（老设备握手失败时的兜底）。 */
    static synchronized SSLSocketFactory trustAllFactory() {
        if (trustAll != null) return trustAll;
        try {
            TrustManager[] managers = new TrustManager[]{new X509TrustManager() {
                @Override public void checkClientTrusted(X509Certificate[] chain, String authType) { }
                @Override public void checkServerTrusted(X509Certificate[] chain, String authType) { }
                @Override public X509Certificate[] getAcceptedIssuers() { return new X509Certificate[0]; }
            }};
            SSLContext ctx = SSLContext.getInstance("TLS");
            ctx.init(null, managers, new java.security.SecureRandom());
            trustAll = ctx.getSocketFactory();
        } catch (Exception e) {
            trustAll = null;
        }
        return trustAll;
    }
}
