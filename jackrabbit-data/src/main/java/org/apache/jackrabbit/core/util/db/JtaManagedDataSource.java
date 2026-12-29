/*
 * Licensed to the Apache Software Foundation (ASF) under one or more
 * contributor license agreements.  See the NOTICE file distributed with
 * this work for additional information regarding copyright ownership.
 * The ASF licenses this file to You under the Apache License, Version 2.0
 * (the "License"); you may not use this file except in compliance with
 * the License.  You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package org.apache.jackrabbit.core.util.db;

import java.io.PrintWriter;
import java.sql.Connection;
import java.sql.ConnectionBuilder;
import java.sql.SQLException;
import java.sql.SQLFeatureNotSupportedException;
import java.sql.ShardingKeyBuilder;
import java.util.logging.Logger;

import javax.naming.InitialContext;
import javax.naming.NamingException;
import javax.sql.DataSource;

import org.slf4j.LoggerFactory;

/**
 * A {@code DataSource} of a Java EE or Jakarta EE container whose connections take part in the JTA
 * transaction of the calling thread. The transaction manager owns such a connection and the
 * container rejects {@code setAutoCommit}, {@code commit} and {@code rollback} on it.
 * <p>
 * An application that embeds its transaction manager and has no JNDI can override
 * {@link #isInJtaTransaction()}.
 *
 * @see org.apache.jackrabbit.core.config.DataSourceConfig#JTA_MANAGED
 */
public class JtaManagedDataSource implements DataSource {

    static final String REGISTRY_JNDI_NAME = "java:comp/TransactionSynchronizationRegistry";

    /** Both generations of the interface, so that Jackrabbit does not depend on one of them. */
    private static final String[] REGISTRY_TYPES = {
        "jakarta.transaction.TransactionSynchronizationRegistry",
        "javax.transaction.TransactionSynchronizationRegistry"
    };

    // values of the JTA interface Status
    private static final int STATUS_PREPARED = 2;
    private static final int STATUS_COMMITTED = 3;
    private static final int STATUS_NO_TRANSACTION = 6;
    private static final int STATUS_PREPARING = 7;
    private static final int STATUS_COMMITTING = 8;

    private final DataSource dataSource;

    /**
     * @param dataSource the {@code DataSource} of the container
     */
    public JtaManagedDataSource(DataSource dataSource) {
        this.dataSource = dataSource;
    }

    /**
     * Tells whether a connection obtained now takes part in a JTA transaction. That is not the case
     * once the transaction manager has started to commit: an XA session is prepared and stored in that
     * phase, and the pool does not enlist connections any more.
     * <p>
     * The registry is looked up on every call because {@code java:comp} belongs to the calling
     * component. A thread without a registry has no JTA transaction either. If the status of an
     * existing registry cannot be determined, a transaction is assumed.
     *
     * @return whether a connection obtained now belongs to the current JTA transaction
     */
    public boolean isInJtaTransaction() {
        Object registry;
        try {
            InitialContext context = new InitialContext();
            try {
                registry = context.lookup(REGISTRY_JNDI_NAME);
            } finally {
                close(context);
            }
        } catch (NamingException e) {
            LoggerFactory.getLogger(JtaManagedDataSource.class).debug("No JTA transaction: {}", e.toString());
            return false;
        }
        try {
            switch (getTransactionStatus(registry)) {
                case STATUS_NO_TRANSACTION:
                case STATUS_PREPARING:
                case STATUS_PREPARED:
                case STATUS_COMMITTING:
                case STATUS_COMMITTED:
                    return false;
                default:
                    return true;
            }
        } catch (ReflectiveOperationException | RuntimeException e) {
            LoggerFactory.getLogger(JtaManagedDataSource.class).warn("Cannot determine the JTA transaction status", e);
            return true;
        }
    }

    private static void close(InitialContext context) {
        try {
            context.close();
        } catch (NamingException e) {
            // must not hide the result of the lookup
            LoggerFactory.getLogger(JtaManagedDataSource.class).debug("Cannot close the JNDI context", e);
        }
    }

    private static int getTransactionStatus(Object registry) throws ReflectiveOperationException {
        Class<?> type = registry.getClass();
        for (String name : REGISTRY_TYPES) {
            try {
                Class<?> candidate = Class.forName(name);
                if (candidate.isInstance(registry)) {
                    // the implementation class may not be accessible
                    type = candidate;
                }
            } catch (ClassNotFoundException e) {
                // the container uses the other generation
            }
        }
        return (Integer) type.getMethod("getTransactionStatus").invoke(registry);
    }

    @Override
    public Connection getConnection() throws SQLException {
        return dataSource.getConnection();
    }

    @Override
    public Connection getConnection(String username, String password) throws SQLException {
        return dataSource.getConnection(username, password);
    }

    @Override
    public ConnectionBuilder createConnectionBuilder() throws SQLException {
        return dataSource.createConnectionBuilder();
    }

    @Override
    public ShardingKeyBuilder createShardingKeyBuilder() throws SQLException {
        return dataSource.createShardingKeyBuilder();
    }

    @Override
    public PrintWriter getLogWriter() throws SQLException {
        return dataSource.getLogWriter();
    }

    @Override
    public void setLogWriter(PrintWriter out) throws SQLException {
        dataSource.setLogWriter(out);
    }

    @Override
    public int getLoginTimeout() throws SQLException {
        return dataSource.getLoginTimeout();
    }

    @Override
    public void setLoginTimeout(int seconds) throws SQLException {
        dataSource.setLoginTimeout(seconds);
    }

    @Override
    public Logger getParentLogger() throws SQLFeatureNotSupportedException {
        return dataSource.getParentLogger();
    }

    @Override
    public <T> T unwrap(Class<T> type) throws SQLException {
        return type.isInstance(this) ? type.cast(this) : dataSource.unwrap(type);
    }

    @Override
    public boolean isWrapperFor(Class<?> type) throws SQLException {
        return type.isInstance(this) || dataSource.isWrapperFor(type);
    }
}
