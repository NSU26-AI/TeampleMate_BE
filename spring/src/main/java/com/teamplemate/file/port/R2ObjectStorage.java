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
import software.amazon.awssdk.services.s3.presigner.S3Presigner;

@Component
public class R2ObjectStorage implements ObjectStoragePort {
    private final R2Properties properties;
    /** presigned URL 최대 유효 시간. AI 서버가 곧바로 내려받는 용도라 길 필요가 없다. */
    static final Duration MAX_PRESIGN_TTL = Duration.ofHours(1);
    private S3Client client;
    private S3Presigner presigner;

    @Autowired
    public R2ObjectStorage(R2Properties properties) { this.properties = properties; }
    R2ObjectStorage(R2Properties properties, S3Client client) { this.properties = properties; this.client = client; }
    R2ObjectStorage(R2Properties properties, S3Client client, S3Presigner presigner) {
        this.properties = properties; this.client = client; this.presigner = presigner;
    }

    private synchronized S3Presigner presigner() {
        properties.requireConfigured();
        if (presigner == null) presigner = buildPresigner(properties,
                URI.create("https://" + properties.accountId() + ".r2.cloudflarestorage.com"));
        return presigner;
    }

    /** 서명은 로컬에서 계산하므로 네트워크를 쓰지 않는다. 클라이언트와 같은 endpoint·path-style·region 설정을 쓴다. */
    static S3Presigner buildPresigner(R2Properties properties, URI endpoint) {
        properties.requireConfigured();
        return S3Presigner.builder().endpointOverride(endpoint).region(Region.of("auto"))
                .credentialsProvider(StaticCredentialsProvider.create(
                        AwsBasicCredentials.create(properties.accessKeyId(), properties.secretAccessKey())))
                .serviceConfiguration(S3Configuration.builder().pathStyleAccessEnabled(true).build())
                .build();
    }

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
    public String presignGet(String key, Duration ttl) {
        if (ttl == null || ttl.isZero() || ttl.isNegative() || ttl.compareTo(MAX_PRESIGN_TTL) > 0) {
            throw new IllegalArgumentException("presigned URL 유효 시간은 1시간 이하의 양수여야 합니다.");
        }
        try {
            return presigner().presignGetObject(r -> r.signatureDuration(ttl)
                    .getObjectRequest(g -> g.bucket(properties.bucket()).key(key))).url().toString();
        } catch (SdkException ex) {
            throw new ApiException(ErrorCode.DEPENDENCY_UNAVAILABLE);
        }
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
    public synchronized void close() {
        if (client != null) client.close();
        if (presigner != null) presigner.close();
    }
}
