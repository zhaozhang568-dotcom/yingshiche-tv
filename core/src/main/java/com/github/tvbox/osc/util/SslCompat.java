package com.github.tvbox.osc.util;

import com.github.tvbox.osc.util.SSL.SSLSocketFactoryCompat;

import java.io.IOException;
import java.security.cert.CertificateException;
import java.util.concurrent.atomic.AtomicReference;

import javax.net.ssl.HostnameVerifier;
import javax.net.ssl.SSLException;
import javax.net.ssl.SSLSession;
import javax.net.ssl.X509TrustManager;

import okhttp3.Interceptor;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;

/**
 * 证书校验收紧：默认走系统校验（严格），只有证书校验真失败
 * （自签/过期/域名不符的源站）才用信任所有证书的孪生客户端重试一次，
 * 保住坏证书源的兼容。正常源不再无条件信任所有证书。
 *
 * 用法：先把 {@link #fallbackInterceptor(AtomicReference)} 加进 builder 建
 * 严格客户端，再调 {@link #bindUnsafeTwin} 生成孪生客户端绑回引用。
 * 由严格客户端 newBuilder 派生的客户端会继承拦截器，降级重试走孪生
 * 客户端的设置（超时/DNS/代理为建孪生时那份），只在证书失败时发生。
 */
public final class SslCompat {
    private SslCompat() {}

    private static final X509TrustManager TRUST_ALL = new X509TrustManager() {
        @Override
        public void checkClientTrusted(java.security.cert.X509Certificate[] chain, String authType)
                throws CertificateException {
        }

        @Override
        public void checkServerTrusted(java.security.cert.X509Certificate[] chain, String authType)
                throws CertificateException {
        }

        @Override
        public java.security.cert.X509Certificate[] getAcceptedIssuers() {
            return new java.security.cert.X509Certificate[]{};
        }
    };

    private static final HostnameVerifier TRUST_ALL_HOSTNAME = new HostnameVerifier() {
        @Override
        public boolean verify(String hostname, SSLSession session) {
            return true;
        }
    };

    /** 把 builder 改成信任所有证书（只给降级孪生客户端用）。 */
    public static void applyUnsafe(OkHttpClient.Builder builder) {
        builder.sslSocketFactory(new SSLSocketFactoryCompat(TRUST_ALL), TRUST_ALL);
        builder.hostnameVerifier(TRUST_ALL_HOSTNAME);
    }

    public static boolean isSslError(Throwable th) {
        while (th != null) {
            if (th instanceof SSLException) return true;
            th = th.getCause();
        }
        return false;
    }

    public static Interceptor fallbackInterceptor(AtomicReference<OkHttpClient> unsafeTwin) {
        return new Interceptor() {
            @Override
            public Response intercept(Chain chain) throws IOException {
                Request request = chain.request();
                try {
                    return chain.proceed(request);
                } catch (IOException error) {
                    OkHttpClient twin = unsafeTwin.get();
                    if (twin == null || !isSslError(error)
                            || !"https".equalsIgnoreCase(request.url().scheme())) {
                        throw error;
                    }
                    LOG.i("echo-ssl 证书校验失败，降级重试: " + request.url().host());
                    return twin.newCall(request).execute();
                }
            }
        };
    }

    /** 由严格客户端派生信任所有证书的孪生客户端（去掉降级拦截器防递归）。 */
    public static OkHttpClient bindUnsafeTwin(OkHttpClient strict, Interceptor fallback,
                                              AtomicReference<OkHttpClient> unsafeTwin) {
        OkHttpClient.Builder builder = strict.newBuilder();
        builder.interceptors().remove(fallback);
        applyUnsafe(builder);
        OkHttpClient twin = builder.build();
        unsafeTwin.set(twin);
        return twin;
    }
}
