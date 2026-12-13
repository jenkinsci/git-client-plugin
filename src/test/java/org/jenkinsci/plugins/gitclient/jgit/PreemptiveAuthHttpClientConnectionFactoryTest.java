package org.jenkinsci.plugins.gitclient.jgit;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.nullValue;
import static org.hamcrest.Matchers.sameInstance;

import java.net.InetSocketAddress;
import java.net.Proxy;
import java.net.URI;
import java.net.URL;
import org.eclipse.jgit.transport.http.HttpConnection;
import org.junit.jupiter.api.Test;

class PreemptiveAuthHttpClientConnectionFactoryTest {

    @Test
    void createWithProxyForwardsProxy() throws Exception {
        Proxy expectedProxy = new Proxy(Proxy.Type.HTTP, new InetSocketAddress("127.0.0.1", 8080));
        Proxy[] captured = new Proxy[1];
        PreemptiveAuthHttpClientConnectionFactory factory =
                new PreemptiveAuthHttpClientConnectionFactory(new SmartCredentialsProvider(null)) {
                    @Override
                    protected HttpConnection innerCreate(final URL url, final Proxy proxy) {
                        captured[0] = proxy;
                        return null;
                    }
                };

        URL url = URI.create("http://example.invalid/repo").toURL();
        factory.create(url, expectedProxy);
        assertThat(captured[0], is(sameInstance(expectedProxy)));

        factory.create(url);
        assertThat(captured[0], is(nullValue()));
    }
}
