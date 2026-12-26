package com.societix.copilot.internal;

import java.time.Duration;
import java.util.concurrent.atomic.AtomicBoolean;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import software.amazon.awssdk.auth.credentials.AwsCredentialsProvider;

/**
 * The AWS credentials provider the Bedrock clients sign with, and a cheap answer to "are there any?".
 *
 * <p>In the application this is the SDK's default chain: environment variables, then web identity, the
 * shared files, the container role and the EC2 instance profile. Credentials are never configuration
 * properties and never logged; only whether the chain found any is.
 *
 * <p>When the chain finds none, the answer is remembered for {@link #RECHECK}, so a host without credentials
 * does not walk the chain (and wait on the instance metadata service) on every request.
 */
final class AwsCredentials implements AutoCloseable {

    static final Duration RECHECK = Duration.ofSeconds(30);

    private static final Logger log = LoggerFactory.getLogger(AwsCredentials.class);

    private final AwsCredentialsProvider provider;
    private final AtomicBoolean warned = new AtomicBoolean();
    private volatile long missingUntil;
    private volatile boolean missing;

    AwsCredentials(AwsCredentialsProvider provider) {
        this.provider = provider;
    }

    AwsCredentialsProvider provider() {
        return provider;
    }

    /** Whether the chain has credentials now. Never throws. */
    boolean available() {
        if (missing && System.nanoTime() - missingUntil < 0) {
            return false;
        }
        try {
            provider.resolveCredentials();
            missing = false;
            warned.set(false);
            return true;
        } catch (RuntimeException exception) {
            missingUntil = System.nanoTime() + RECHECK.toNanos();
            missing = true;
            if (warned.compareAndSet(false, true)) {
                log.warn("Copilot models: the AWS default credentials provider chain found no credentials, so "
                        + "every Bedrock model abstains. Set AWS_ACCESS_KEY_ID and AWS_SECRET_ACCESS_KEY, or run "
                        + "with an IAM role");
            }
            return false;
        }
    }

    /** For {@code societix.copilot.models.require-credentials}: fails startup when there are none. */
    void require() {
        if (!available()) {
            throw new IllegalStateException("societix.copilot.models.require-credentials is true, but the AWS "
                    + "default credentials provider chain found no credentials. Set AWS_ACCESS_KEY_ID and "
                    + "AWS_SECRET_ACCESS_KEY in the environment, or run with an IAM role or instance profile");
        }
    }

    @Override
    public void close() throws Exception {
        if (provider instanceof AutoCloseable closeable) {
            closeable.close();
        }
    }
}
