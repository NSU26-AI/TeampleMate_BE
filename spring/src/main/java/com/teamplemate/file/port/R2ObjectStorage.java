package com.teamplemate.file.port;

import com.teamplemate.shared.error.ApiException;
import com.teamplemate.shared.error.ErrorCode;
import jakarta.annotation.PreDestroy;
import java.net.URI;
import java.time.Duration;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.core.checksums.RequestChecksumCalculation;
import software.amazon.awssdk.core.checksums.ResponseChecksumValidation;
import software.amazon.awssdk.core.exception.SdkException;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.http.urlconnection.UrlConnectionHttpClient;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.retries.StandardRetryStrategy;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.S3Configuration;

@Component
public class R2ObjectStorage implements ObjectStoragePort {
    private final R2Properties properties;
    private S3Client client;

    @Autowired
    public R2ObjectStorage(R2Properties properties) { this.properties = properties; }
    R2ObjectStorage(R2Properties properties, S3Client client) { this.properties = properties; this.client = client; }

    private synchronized S3Client client() {
        properties.requireConfigured();
        if (client == null) client = buildClient(properties,
                URI.create("https://" + properties.accountId() + ".r2.cloudflarestorage.com"));
        return client;
    }

    static S3Client buildClient(R2Properties properties, URI endpoint) {
        properties.requireConfigured();
        return S3Client.builder().endpointOverride(endpoint).region(Region.of("auto"))
                .credentialsProvider(StaticCredentialsProvider.create(
                        AwsBasicCredentials.create(properties.accessKeyId(), properties.secretAccessKey())))
                .serviceConfiguration(S3Configuration.builder().pathStyleAccessEnabled(true).chunkedEncodingEnabled(false).build())
                .requestChecksumCalculation(RequestChecksumCalculation.WHEN_REQUIRED)
                .responseChecksumValidation(ResponseChecksumValidation.WHEN_REQUIRED)
                .httpClientBuilder(UrlConnectionHttpClient.builder().connectionTimeout(Duration.ofSeconds(3)).socketTimeout(Duration.ofSeconds(15)))
                .overrideConfiguration(c -> c.apiCallTimeout(Duration.ofSeconds(30)).apiCallAttemptTimeout(Duration.ofSeconds(20))
                        .retryStrategy(StandardRetryStrategy.builder().maxAttempts(1).build()))
                .build();
    }

    @Override public void requireConfigured() { properties.requireConfigured(); }

    @Override
    public void put(String key, String mimeType, byte[] content) {
        try {
            client().putObject(b -> b.bucket(properties.bucket()).key(key).contentType(mimeType)
                    .contentLength((long) content.length).cacheControl("private, no-store"), RequestBody.fromBytes(content));
        } catch (SdkException | IllegalArgumentException ex) {
            throw new ApiException(ErrorCode.DEPENDENCY_UNAVAILABLE);
        }
    }

    @Override
    public void delete(String key) {
        try { client().deleteObject(b -> b.bucket(properties.bucket()).key(key)); }
        catch (SdkException | IllegalArgumentException ex) { throw new ApiException(ErrorCode.DEPENDENCY_UNAVAILABLE); }
    }

    @Override
    public StoredObject open(String key) {
        try {
            var response = client().getObject(b -> b.bucket(properties.bucket()).key(key));
            Long size = response.response().contentLength();
            if (size == null || size < 0) {
                response.abort();
                throw new ApiException(ErrorCode.DEPENDENCY_UNAVAILABLE);
            }
            return new StoredObject(new ObjectReadStream(response, size), size);
        } catch (SdkException | IllegalArgumentException ex) {
            throw new ApiException(ErrorCode.DEPENDENCY_UNAVAILABLE);
        }
    }

    @PreDestroy
    public synchronized void close() { if (client != null) client.close(); }
}
