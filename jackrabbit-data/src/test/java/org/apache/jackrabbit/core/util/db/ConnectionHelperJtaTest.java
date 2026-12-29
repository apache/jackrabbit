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

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.ConnectionBuilder;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.ShardingKeyBuilder;
import java.util.Hashtable;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import javax.naming.Context;
import javax.naming.NameNotFoundException;
import javax.naming.NamingException;
import javax.naming.spi.InitialContextFactory;
import javax.sql.DataSource;

import org.apache.commons.dbcp2.BasicDataSource;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

/**
 * Checks who controls the JDBC transaction of a {@link ConnectionHelper}: the helper itself, or the
 * JTA transaction manager if the connections of the data source take part in its transactions.
 */
public class ConnectionHelperJtaTest {

    private static final int STATUS_ACTIVE = 0;
    private static final int STATUS_PREPARED = 2;
    private static final int STATUS_UNKNOWN = 5;
    private static final int STATUS_NO_TRANSACTION = 6;
    private static final int STATUS_PREPARING = 7;
    private static final int STATUS_COMMITTING = 8;

    private final BasicDataSource pool = new BasicDataSource();
    private String previousContextFactory;

    @Before
    public void setUp() throws SQLException {
        System.setProperty("derby.stream.error.file", "target/derby-connectionhelperjtatest.log");
        previousContextFactory =
                System.setProperty(Context.INITIAL_CONTEXT_FACTORY, RegistryContextFactory.class.getName());
        pool.setUrl("jdbc:derby:memory:jta;create=true");
        execute("CREATE TABLE BUNDLE (ID INT PRIMARY KEY)");
    }

    @After
    public void tearDown() throws SQLException {
        execute("DROP TABLE BUNDLE");
        pool.close();
        RegistryContextFactory.registry = null;
        RegistryContextFactory.closeFails = false;
        if (previousContextFactory == null) {
            System.clearProperty(Context.INITIAL_CONTEXT_FACTORY);
        } else {
            System.setProperty(Context.INITIAL_CONTEXT_FACTORY, previousContextFactory);
        }
    }

    @Test
    public void ownPoolIgnoresJtaTransaction() throws SQLException {
        RegistryContextFactory.registry = new Registry(STATUS_ACTIVE);

        assertFailedBatchIsRolledBack(new ConnectionHelper(pool, false));
    }

    @Test
    public void managedPoolUsesLocalTransactionWithoutJtaTransaction() throws SQLException {
        RegistryContextFactory.registry = new Registry(STATUS_NO_TRANSACTION);

        assertFailedBatchIsRolledBack(managedHelper(pool));
    }

    @Test
    public void managedPoolUsesLocalTransactionWhileTransactionManagerCommits() throws SQLException {
        ConnectionHelper helper = managedHelper(pool);

        for (int status : new int[] {STATUS_PREPARING, STATUS_PREPARED, STATUS_COMMITTING}) {
            RegistryContextFactory.registry = new Registry(status);
            assertFailedBatchIsRolledBack(helper);
        }

        helper.startBatch();
        helper.update("INSERT INTO BUNDLE VALUES (1)");
        helper.endBatch(true);
        assertEquals(1, rows());
    }

    @Test
    public void enlistedConnectionRejectsBatchButExecutesStatements() throws SQLException {
        RegistryContextFactory.registry = new Registry(STATUS_ACTIVE);
        try (Connection transaction = pool.getConnection()) {
            transaction.setAutoCommit(false);
            ConnectionHelper helper = managedHelper(enlisting(transaction));

            assertThrows(SQLException.class, helper::startBatch);
            assertFalse(helper.inBatchMode());
            assertEquals(1, helper.update("INSERT INTO BUNDLE VALUES (1)"));

            transaction.rollback();
        }
        assertEquals(0, rows());
    }

    @Test
    public void statementIsNotRepeatedDuringJtaTransaction() {
        RegistryContextFactory.registry = new Registry(STATUS_ACTIVE);
        AtomicInteger attempts = new AtomicInteger();
        DataSource failing = proxy(DataSource.class, (method, args) -> {
            attempts.incrementAndGet();
            throw new SQLException("transaction rolled back");
        });
        // blocks until the connection is back, i.e. forever in this case
        ConnectionHelper helper = new ConnectionHelper(new JtaManagedDataSource(failing), true);

        assertThrows(SQLException.class, () -> helper.exec("SELECT * FROM BUNDLE"));
        assertEquals(1, attempts.get());
    }

    @Test
    public void connectionIsClosedIfAutoCommitIsRejected() throws SQLException {
        AtomicBoolean closed = new AtomicBoolean();
        Connection enlisted = proxy(Connection.class, (method, args) -> {
            switch (method.getName()) {
                case "getAutoCommit":
                case "isClosed":
                    return false;
                case "close":
                    closed.set(true);
                    return null;
                default:
                    throw new SQLException(method.getName() + " during a managed transaction");
            }
        });
        ConnectionHelper helper = new ConnectionHelper(proxy(DataSource.class, (method, args) -> enlisted), false);

        assertThrows(SQLException.class, () -> helper.getConnection(false));
        assertTrue(closed.get());
    }

    @Test
    public void registryIsLookedUpForEachCaller() {
        ConnectionHelper helper = managedHelper(pool);
        assertFalse(helper.isInJtaTransaction());

        RegistryContextFactory.registry = new Registry(STATUS_ACTIVE);
        assertTrue(helper.isInJtaTransaction());

        RegistryContextFactory.registry = null;
        assertFalse(helper.isInJtaTransaction());
    }

    @Test
    public void failureToCloseTheContextKeepsTheResult() {
        RegistryContextFactory.registry = new Registry(STATUS_ACTIVE);
        RegistryContextFactory.closeFails = true;

        assertTrue(managedHelper(pool).isInJtaTransaction());
    }

    @Test
    public void undeterminedStatusCountsAsTransaction() {
        ConnectionHelper helper = managedHelper(pool);

        RegistryContextFactory.registry = new Registry(STATUS_UNKNOWN);
        assertTrue(helper.isInJtaTransaction());

        RegistryContextFactory.registry = new Object();
        assertTrue(helper.isInJtaTransaction());
    }

    @Test
    public void buildersOfTheDataSourceAreUsed() throws SQLException {
        ConnectionBuilder connectionBuilder = proxy(ConnectionBuilder.class, (method, args) -> null);
        ShardingKeyBuilder shardingKeyBuilder = proxy(ShardingKeyBuilder.class, (method, args) -> null);
        DataSource dataSource = new JtaManagedDataSource(proxy(DataSource.class, (method, args) ->
                method.getName().equals("createConnectionBuilder") ? connectionBuilder : shardingKeyBuilder));

        assertSame(connectionBuilder, dataSource.createConnectionBuilder());
        assertSame(shardingKeyBuilder, dataSource.createShardingKeyBuilder());
    }

    private void assertFailedBatchIsRolledBack(ConnectionHelper helper) throws SQLException {
        helper.startBatch();
        helper.update("INSERT INTO BUNDLE VALUES (1)");
        assertThrows(SQLException.class, () -> helper.update("INSERT INTO BUNDLE VALUES (1)"));
        helper.endBatch(false);

        assertEquals(0, rows());
    }

    private static ConnectionHelper managedHelper(DataSource dataSource) {
        return new ConnectionHelper(new JtaManagedDataSource(dataSource), false);
    }

    /** Like a container: one connection per transaction, without access to the transaction control. */
    private static DataSource enlisting(Connection connection) {
        Connection enlisted = proxy(Connection.class, (method, args) -> {
            switch (method.getName()) {
                case "close":
                    return null;
                case "setAutoCommit":
                case "commit":
                case "rollback":
                    throw new SQLException(method.getName() + " during a managed transaction");
                default:
                    return method.invoke(connection, args);
            }
        });
        return proxy(DataSource.class, (method, args) -> enlisted);
    }

    private static <T> T proxy(Class<T> type, Handler handler) {
        return type.cast(Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[] {type},
                (proxy, method, args) -> {
                    try {
                        return handler.handle(method, args);
                    } catch (InvocationTargetException e) {
                        throw e.getCause();
                    }
                }));
    }

    private int rows() throws SQLException {
        try (Connection connection = pool.getConnection();
             ResultSet result = connection.createStatement().executeQuery("SELECT COUNT(*) FROM BUNDLE")) {
            result.next();
            return result.getInt(1);
        }
    }

    private void execute(String sql) throws SQLException {
        try (Connection connection = pool.getConnection()) {
            connection.createStatement().execute(sql);
        }
    }

    private interface Handler {
        Object handle(java.lang.reflect.Method method, Object[] args) throws Throwable;
    }

    /** Stands in for the TransactionSynchronizationRegistry of the container. */
    public static final class Registry {

        private final int status;

        Registry(int status) {
            this.status = status;
        }

        public int getTransactionStatus() {
            return status;
        }
    }

    /** JNDI provider with the registry as its only entry. */
    public static final class RegistryContextFactory implements InitialContextFactory {

        private static Object registry;
        private static boolean closeFails;

        @Override
        public Context getInitialContext(Hashtable<?, ?> environment) {
            return proxy(Context.class, (method, args) -> {
                if (method.getName().equals("close")) {
                    if (closeFails) {
                        throw new NamingException("close");
                    }
                    return null;
                }
                if (registry == null || !JtaManagedDataSource.REGISTRY_JNDI_NAME.equals(args[0])) {
                    throw new NameNotFoundException(String.valueOf(args[0]));
                }
                return registry;
            });
        }
    }
}
