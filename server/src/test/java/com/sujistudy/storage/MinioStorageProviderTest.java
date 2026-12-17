package com.sujistudy.storage;

import io.minio.GetPresignedObjectUrlArgs;
import io.minio.MinioClient;
import io.minio.http.Method;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.time.Duration;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class MinioStorageProviderTest {

    @Test
    void presignsPartPutUrlWithBoundedExpiry() throws Exception {
        MinioClient client = mock(MinioClient.class);
        when(client.getPresignedObjectUrl(any(GetPresignedObjectUrlArgs.class)))
                .thenReturn("http://127.0.0.1:9000/sujistudy/uploads/upload-1/part-2?X-Amz-Signature=abc");
        var provider = new MinioStorageProvider(client, "sujistudy");

        Optional<String> url = provider.presignPartUrl("upload-1", 2, Duration.ofSeconds(300));

        assertTrue(url.isPresent());
        assertEquals("http://127.0.0.1:9000/sujistudy/uploads/upload-1/part-2?X-Amz-Signature=abc", url.get());
        var captor = ArgumentCaptor.forClass(GetPresignedObjectUrlArgs.class);
        verify(client).getPresignedObjectUrl(captor.capture());
        GetPresignedObjectUrlArgs args = captor.getValue();
        assertEquals(Method.PUT, args.method());
        assertEquals("sujistudy", args.bucket());
        assertEquals("uploads/upload-1/part-2", args.object());
        assertEquals(300, args.expiry());
    }

    @Test
    void returnsEmptyWhenPresignIsDisabled() {
        MinioClient client = mock(MinioClient.class);
        var provider = new MinioStorageProvider(client, "sujistudy", false, "access", "secret", "");

        assertTrue(provider.presignPartUrl("upload-1", 1, Duration.ofSeconds(300)).isEmpty());
        assertTrue(provider.presignPartUrl(null, 1, Duration.ofSeconds(300)).isEmpty());
        assertTrue(provider.presignPartUrl("upload-1", 0, Duration.ofSeconds(300)).isEmpty());
    }

    @Test
    void signsPresignedUrlWithPublicEndpointHost() throws Exception {
        MinioClient client = mock(MinioClient.class);
        var provider = new MinioStorageProvider(client, "sujistudy", true, "access-key", "secret-key",
                "https://files.example.com");

        String url = provider.presignPartUrl("upload-1", 1, Duration.ofSeconds(300)).orElseThrow();

        assertThat(url).startsWith("https://files.example.com/sujistudy/uploads/upload-1/part-1?");
        assertThat(url).contains("X-Amz-Signature=");
        verify(client, never()).getPresignedObjectUrl(any(GetPresignedObjectUrlArgs.class));
    }
}
