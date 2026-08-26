package com.learn.idgen;

/**
 * Resolves workerId at startup. Mutual exclusion across processes is a deploy contract;
 * this type only parses and range-checks later.
 */
public sealed interface WorkerIdProvider
        permits WorkerIdProvider.Manual, WorkerIdProvider.Env, WorkerIdProvider.Hostname {

    int resolve();

    record Manual(int workerId) implements WorkerIdProvider {
        @Override
        public int resolve() {
            return workerId;
        }
    }

    record Env(String variableName) implements WorkerIdProvider {
        public Env {
            if (variableName == null || variableName.isBlank()) {
                throw new InvalidIdGeneratorConfigException(
                        "environment variable name must not be blank");
            }
        }

        public Env() {
            this("LEARN_IDGEN_WORKER_ID");
        }

        @Override
        public int resolve() {
            String raw = System.getenv(variableName);
            if (raw == null || raw.isBlank()) {
                throw new InvalidIdGeneratorConfigException(
                        "environment variable " + variableName + " is missing");
            }
            try {
                return Integer.parseInt(raw.trim());
            } catch (NumberFormatException ex) {
                throw new InvalidIdGeneratorConfigException(
                        "environment variable " + variableName + " is not an integer: " + raw, ex);
            }
        }
    }

    record Hostname(String envName) implements WorkerIdProvider {
        public Hostname {
            if (envName == null || envName.isBlank()) {
                throw new InvalidIdGeneratorConfigException("hostname env name must not be blank");
            }
        }

        public Hostname() {
            this("HOSTNAME");
        }

        @Override
        public int resolve() {
            String host = System.getenv(envName);
            if (host == null || host.isBlank()) {
                throw new InvalidIdGeneratorConfigException(envName + " is not set");
            }
            int dash = host.lastIndexOf('-');
            String suffix = dash >= 0 ? host.substring(dash + 1) : host;
            try {
                return Integer.parseInt(suffix.trim());
            } catch (NumberFormatException ex) {
                throw new InvalidIdGeneratorConfigException(
                        "cannot parse workerId from " + envName + "=" + host, ex);
            }
        }
    }
}
