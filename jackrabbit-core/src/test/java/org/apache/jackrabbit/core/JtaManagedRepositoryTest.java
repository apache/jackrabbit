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
package org.apache.jackrabbit.core;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.StringReader;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Hashtable;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import javax.jcr.RepositoryException;
import javax.jcr.Session;
import javax.jcr.SimpleCredentials;
import javax.jcr.observation.Event;
import javax.naming.Context;
import javax.naming.NameNotFoundException;
import javax.naming.spi.InitialContextFactory;
import javax.sql.DataSource;
import javax.transaction.Status;
import javax.transaction.SystemException;
import javax.transaction.xa.XAResource;
import javax.transaction.xa.Xid;

import org.apache.commons.io.FileUtils;
import org.apache.jackrabbit.core.config.RepositoryConfig;
import org.apache.jackrabbit.core.data.DataIdentifier;
import org.apache.jackrabbit.core.data.DataStore;
import org.apache.jackrabbit.core.observation.SynchronousEventListener;
import org.h2.jdbcx.JdbcConnectionPool;
import org.xml.sax.InputSource;

import junit.framework.TestCase;

/**
 * A repository whose file systems, persistence managers and data store share a data source that
 * takes part in JTA transactions.
 */
public class JtaManagedRepositoryTest extends TestCase {

    private static final String STORES =
            "<FileSystem class='org.apache.jackrabbit.core.fs.db.DbFileSystem'>"
            + "<param name='dataSourceName' value='managed'/><param name='schema' value='default'/>"
            + "<param name='schemaObjectPrefix' value='FS_%1$s_'/></FileSystem>"
            + "<PersistenceManager class='org.apache.jackrabbit.core.persistence.pool.H2PersistenceManager'>"
            + "<param name='dataSourceName' value='managed'/>"
            + "<param name='schemaObjectPrefix' value='PM_%1$s_'/></PersistenceManager>";

    private static final String CONFIGURATION =
            "<Repository><DataSources><DataSource name='managed'>"
            + "<param name='driver' value='javax.naming.InitialContext'/><param name='url' value='jdbc/managed'/>"
            + "<param name='databaseType' value='h2'/><param name='jtaManaged' value='true'/>"
            + "</DataSource></DataSources>"
            + "<FileSystem class='org.apache.jackrabbit.core.fs.db.DbFileSystem'>"
            + "<param name='dataSourceName' value='managed'/><param name='schema' value='default'/>"
            + "<param name='schemaObjectPrefix' value='FS_'/></FileSystem>"
            + "<Security appName='Jackrabbit'>"
            + "<SecurityManager class='org.apache.jackrabbit.core.security.simple.SimpleSecurityManager'/>"
            + "<AccessManager class='org.apache.jackrabbit.core.security.simple.SimpleAccessManager'/>"
            + "<LoginModule class='org.apache.jackrabbit.core.security.simple.SimpleLoginModule'/></Security>"
            + "<Workspaces rootPath='${rep.home}/workspaces' defaultWorkspace='default'/>"
            + "<Workspace name='${wsp.name}'>" + String.format(STORES, "${wsp.name}") + "</Workspace>"
            + "<Versioning rootPath='${rep.home}/version'>" + String.format(STORES, "VERSION") + "</Versioning>"
            + "<DataStore class='org.apache.jackrabbit.core.data.db.DbDataStore'>"
            + "<param name='dataSourceName' value='managed'/></DataStore>"
            + "%s</Repository>";

    private static final String CLUSTER =
            "<Cluster id='node' syncDelay='3600000'>"
            + "<Journal class='org.apache.jackrabbit.core.journal.DatabaseJournal'>"
            + "<param name='revision' value='${rep.home}/revision.log'/>"
            + "<param name='dataSourceName' value='managed'/></Journal></Cluster>";

    private final SimpleCredentials credentials = new SimpleCredentials("admin", "admin".toCharArray());
    private String previousContextFactory;
    private File home;
    private Container container;
    private RepositoryImpl repository;

    @Override
    protected void setUp() throws Exception {
        previousContextFactory = System.setProperty(Context.INITIAL_CONTEXT_FACTORY, Container.class.getName());
        container = new Container();
        Container.current = container;
        home = new File("target", "jta-managed-repository");
        FileUtils.deleteDirectory(home);
        startRepository("");
    }

    private void startRepository(String cluster) throws Exception {
        repository = RepositoryImpl.create(RepositoryConfig.create(
                new InputSource(new StringReader(CONFIGURATION.replace("%s", cluster))), home.getPath()));
    }

    @Override
    protected void tearDown() throws Exception {
        repository.shutdown();
        container.pool.dispose();
        Container.current = null;
        FileUtils.deleteDirectory(home);
        if (previousContextFactory == null) {
            System.clearProperty(Context.INITIAL_CONTEXT_FACTORY);
        } else {
            System.setProperty(Context.INITIAL_CONTEXT_FACTORY, previousContextFactory);
        }
    }

    public void testEnlistedSessionIsStoredWhileTransactionManagerCommits() throws Exception {
        assertEnlistedSessionIsStored("enlisted");
    }

    public void testClusterJournalIsWrittenWhileTransactionManagerCommits() throws Exception {
        repository.shutdown();
        startRepository(CLUSTER);
        long revision = container.queryLong("SELECT REVISION_ID FROM GLOBAL_REVISION");

        assertEnlistedSessionIsStored("journaled");

        assertEquals(revision + 1, container.queryLong("SELECT REVISION_ID FROM GLOBAL_REVISION"));
        assertEquals(1, container.queryLong(
                "SELECT COUNT(*) FROM JOURNAL WHERE REVISION_ID = " + (revision + 1)));
    }

    public void testClusterJournalStaysTransactionalAfterRejectedSave() throws Exception {
        repository.shutdown();
        startRepository(CLUSTER);
        Session session = repository.login(credentials);
        container.begin();
        session.getRootNode().addNode("rejected");
        try {
            session.save();
            fail("the session does not take part in the transaction");
        } catch (RepositoryException expected) {
            container.rollback();
        }
        long revision = container.queryLong("SELECT REVISION_ID FROM GLOBAL_REVISION");

        // the prepared session has locked the journal by incrementing the revision
        XAResource xaResource = (XAResource) repository.login(credentials);
        Xid xid = new SingleXid();
        xaResource.start(xid, XAResource.TMNOFLAGS);
        ((Session) xaResource).getRootNode().addNode("undone");
        ((Session) xaResource).save();
        xaResource.end(xid, XAResource.TMSUCCESS);
        xaResource.prepare(xid);
        xaResource.rollback(xid);

        assertEquals(revision, container.queryLong("SELECT REVISION_ID FROM GLOBAL_REVISION"));
        assertNodeExists("undone", false);
    }

    private void assertEnlistedSessionIsStored(String name) throws Exception {
        Session session = repository.login(credentials);
        UserTransactionImpl jcrTransaction = new UserTransactionImpl(session);

        container.begin();
        jcrTransaction.begin();
        session.getRootNode().addNode(name);
        session.save();
        container.commit(jcrTransaction);

        assertNodeExists(name, true);
        assertEquals("batches that were started, but not ended", 0, container.openConnections());
    }

    public void testSaveOfOtherSessionIsRejectedDuringTransaction() throws Exception {
        Session reader = repository.login(credentials);
        AtomicInteger events = new AtomicInteger();
        SynchronousEventListener listener = iterator -> events.incrementAndGet();
        reader.getWorkspace().getObservationManager()
                .addEventListener(listener, Event.NODE_ADDED, "/", true, null, null, false);
        Session session = repository.login(credentials);

        container.begin();
        session.getRootNode().addNode("rejected");
        try {
            session.save();
            fail("the node would stay visible after a rollback of the JTA transaction");
        } catch (RepositoryException expected) {
            assertTrue(expected.getCause().getMessage(), expected.getCause().getMessage().contains("JTA transaction"));
        } finally {
            container.rollback();
        }

        assertEquals(0, events.get());
        assertNodeExists("rejected", false);

        // the same session can save again outside of the transaction
        session.save();
        assertNodeExists("rejected", true);
    }

    public void testBinaryIsRolledBackWithTransaction() throws Exception {
        DataStore dataStore = repository.context.getDataStore();
        byte[] content = new byte[1000];

        container.begin();
        DataIdentifier id = dataStore.addRecord(new ByteArrayInputStream(content)).getIdentifier();
        assertNotNull(dataStore.getRecordIfStored(id));
        container.rollback();

        assertNull(dataStore.getRecordIfStored(id));
    }

    public void testFirstLoginReadsFileSystemDuringTransaction() throws Exception {
        container.begin();
        try {
            // creates the lock manager, which reads its file from the database file system
            Session session = repository.login(credentials);
            assertFalse(session.getRootNode().isLocked());
        } finally {
            container.rollback();
        }
    }

    private void assertNodeExists(String name, boolean expected) throws RepositoryException {
        Session session = repository.login(credentials);
        try {
            assertEquals(expected, session.getRootNode().hasNode(name));
        } finally {
            session.logout();
        }
    }

    private static final class SingleXid implements Xid {

        @Override
        public int getFormatId() {
            return 1;
        }

        @Override
        public byte[] getGlobalTransactionId() {
            return new byte[] {1};
        }

        @Override
        public byte[] getBranchQualifier() {
            return new byte[] {1};
        }
    }

    /** JNDI provider, transaction registry and data source of a minimal container. */
    public static final class Container implements InitialContextFactory {

        private static Container current;

        private final JdbcConnectionPool pool =
                JdbcConnectionPool.create("jdbc:h2:mem:managed-" + UUID.randomUUID(), "sa", "");
        private Connection enlisted;
        private UserTransactionImpl completing;

        void begin() throws SQLException {
            enlisted = pool.getConnection();
            enlisted.setAutoCommit(false);
        }

        /** Ends the JDBC branch first and then prepares and commits the JCR branch. */
        void commit(UserTransactionImpl jcrTransaction) throws Exception {
            enlisted.commit();
            end();
            completing = jcrTransaction;
            try {
                jcrTransaction.commit();
            } finally {
                completing = null;
            }
        }

        void rollback() throws SQLException {
            enlisted.rollback();
            end();
        }

        private void end() throws SQLException {
            enlisted.setAutoCommit(true);
            enlisted.close();
            enlisted = null;
        }

        public int getTransactionStatus() throws SystemException {
            if (completing != null) {
                return completing.getStatus();
            }
            return enlisted != null ? Status.STATUS_ACTIVE : Status.STATUS_NO_TRANSACTION;
        }

        int openConnections() {
            return pool.getActiveConnections();
        }

        long queryLong(String sql) throws SQLException {
            try (Connection connection = pool.getConnection();
                 ResultSet result = connection.createStatement().executeQuery(sql)) {
                result.next();
                return result.getLong(1);
            }
        }

        @Override
        public Context getInitialContext(Hashtable<?, ?> environment) {
            return proxy(Context.class, (proxy, method, args) -> {
                if (method.getName().equals("close")) {
                    return null;
                }
                switch (String.valueOf(args[0])) {
                    case "java:comp/TransactionSynchronizationRegistry":
                        return current;
                    case "jdbc/managed":
                        return proxy(DataSource.class, (dataSource, getConnection, none) -> current.connection());
                    default:
                        throw new NameNotFoundException(String.valueOf(args[0]));
                }
            });
        }

        private Connection connection() throws SQLException {
            if (enlisted == null) {
                return pool.getConnection();
            }
            Connection connection = enlisted;
            return proxy(Connection.class, (proxy, method, args) -> {
                switch (method.getName()) {
                    case "close":
                        return null;
                    case "setAutoCommit":
                    case "commit":
                    case "rollback":
                        throw new SQLException(method.getName() + " during a managed transaction");
                    default:
                        try {
                            return method.invoke(connection, args);
                        } catch (InvocationTargetException e) {
                            throw e.getCause();
                        }
                }
            });
        }

        private static <T> T proxy(Class<T> type, InvocationHandler handler) {
            return type.cast(Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[] {type}, handler));
        }
    }
}
