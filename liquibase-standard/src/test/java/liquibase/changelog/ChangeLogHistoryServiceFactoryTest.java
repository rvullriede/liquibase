package liquibase.changelog;

import liquibase.Liquibase;
import liquibase.Scope;
import liquibase.database.Database;
import liquibase.database.DatabaseFactory;
import liquibase.database.core.PostgresDatabase;
import liquibase.database.jvm.JdbcConnection;
import liquibase.resource.ClassLoaderResourceAccessor;
import org.junit.Before;
import org.junit.Test;

import java.lang.reflect.Field;
import java.sql.DriverManager;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

public class ChangeLogHistoryServiceFactoryTest {

    private ChangeLogHistoryServiceFactory factory;

    @Before
    public void setUp() {
        factory = Scope.getCurrentScope().getSingleton(ChangeLogHistoryServiceFactory.class);
        factory.resetAll();
    }

    /**
     * Regression test for cross-module state corruption in parallel (-T) Maven reactor builds:
     * two pre-configured services registered for two different databases must resolve back to
     * their own database, not collapse into a single shared instance. Before the fix, registering
     * through the generic {@link ChangeLogHistoryServiceFactory#register(ChangeLogHistoryService)}
     * path let {@link liquibase.plugin.AbstractPluginFactory#getPlugins} silently collapse both
     * registrations into one, because its TreeSet orders candidates by (priority, class name) and
     * both services share the same class and priority.
     */
    @Test
    public void registerForDatabaseIsolatesInstancesPerDatabase() {
        PostgresDatabase databaseA = new PostgresDatabase();
        PostgresDatabase databaseB = new PostgresDatabase();
        ChangeLogHistoryService serviceA = new StandardChangeLogHistoryService();
        serviceA.setDatabase(databaseA);
        ChangeLogHistoryService serviceB = new StandardChangeLogHistoryService();
        serviceB.setDatabase(databaseB);

        factory.registerForDatabase(databaseA, serviceA);
        factory.registerForDatabase(databaseB, serviceB);

        assertThat(factory.getChangeLogService(databaseA)).isSameAs(serviceA);
        assertThat(factory.getChangeLogService(databaseB)).isSameAs(serviceB);
        assertThat(factory.getChangeLogService(databaseA))
                .isNotSameAs(factory.getChangeLogService(databaseB));
    }

    /**
     * Regression test: {@link ChangeLogHistoryServiceFactory#resetDatabase} must invalidate only the
     * given database's service, unlike {@link ChangeLogHistoryServiceFactory#resetAll()} which (by
     * design) invalidates and drops every database's entry. Several command-step cleanUp() paths used
     * to call the blanket resetAll() on every command completion; since this factory is a single
     * JVM-wide singleton (since #7877), that discarded other concurrently-running Maven modules'
     * cached services too.
     */
    @Test
    public void resetDatabaseOnlyAffectsGivenDatabase() {
        PostgresDatabase databaseA = new PostgresDatabase();
        PostgresDatabase databaseB = new PostgresDatabase();
        RecordingChangeLogHistoryService serviceA = new RecordingChangeLogHistoryService();
        serviceA.setDatabase(databaseA);
        RecordingChangeLogHistoryService serviceB = new RecordingChangeLogHistoryService();
        serviceB.setDatabase(databaseB);

        factory.registerForDatabase(databaseA, serviceA);
        factory.registerForDatabase(databaseB, serviceB);

        factory.resetDatabase(databaseA);

        assertThat(serviceA.resetCount).isEqualTo(1);
        assertThat(serviceB.resetCount).isZero();
    }

    /**
     * resetDatabase() resets the service in place rather than evicting it. The binding survives, so a
     * database used for more than one command in the same JVM run - e.g. an offline connection, whose
     * service the generic plugin lookup cannot rebuild - keeps its own service for the next command
     * instead of silently falling back to StandardChangeLogHistoryService.
     */
    @Test
    public void resetDatabaseKeepsTheServiceBoundToItsDatabase() {
        PostgresDatabase database = new PostgresDatabase();
        ChangeLogHistoryService service = new StandardChangeLogHistoryService();
        service.setDatabase(database);
        factory.registerForDatabase(database, service);

        factory.resetDatabase(database);

        assertThat(factory.getChangeLogService(database)).isSameAs(service);
    }

    /**
     * A service registered for a database never enters the plugin registry, so resetAll()'s loop over
     * findAllInstances() does not reach it. It must still be reset before the map is cleared, or a full
     * teardown would silently drop it without invalidating it.
     */
    @Test
    public void resetAllResetsServicesRegisteredForADatabase() {
        PostgresDatabase database = new PostgresDatabase();
        RecordingChangeLogHistoryService registered = new RecordingChangeLogHistoryService();
        registered.setDatabase(database);
        factory.registerForDatabase(database, registered);

        factory.resetAll();

        assertThat(registered.resetCount).isEqualTo(1);
    }

    /**
     * The factory is a JVM-wide singleton, so a service it keeps past its database's close() pins that
     * database, its connection and whatever the caller reaches through it (e.g. a closed Spring
     * application context, via the DataSource) for the life of the JVM.
     */
    @Test
    public void closingTheDatabaseAfterAnUpdateReleasesItsService() throws Exception {
        Database database = DatabaseFactory.getInstance().findCorrectDatabaseImplementation(new JdbcConnection(
                DriverManager.getConnection("jdbc:h2:mem:ChangeLogHistoryServiceFactoryTest", "sa", "")));
        Liquibase liquibase = new Liquibase("liquibase/test-changelog-one-table.xml",
                new ClassLoaderResourceAccessor(), database);
        liquibase.update();
        assertThat(holdsServiceFor(database)).isTrue();

        liquibase.close();

        assertThat(holdsServiceFor(database)).isFalse();
    }

    /**
     * unregisterDatabase() runs when a database is closed, which can happen while other executions are
     * still running against other databases. It must end only the closed database's binding.
     */
    @Test
    public void unregisterDatabaseOnlyAffectsGivenDatabase() throws Exception {
        PostgresDatabase databaseA = new PostgresDatabase();
        PostgresDatabase databaseB = new PostgresDatabase();
        ChangeLogHistoryService serviceA = new StandardChangeLogHistoryService();
        serviceA.setDatabase(databaseA);
        ChangeLogHistoryService serviceB = new StandardChangeLogHistoryService();
        serviceB.setDatabase(databaseB);
        factory.registerForDatabase(databaseA, serviceA);
        factory.registerForDatabase(databaseB, serviceB);

        factory.unregisterDatabase(databaseA);

        assertThat(holdsServiceFor(databaseA)).isFalse();
        assertThat(factory.getChangeLogService(databaseB)).isSameAs(serviceB);
    }

    /**
     * Scans by identity rather than looking the database up: a JDBC database's hashCode follows its
     * connection's, which changes once the connection is closed.
     */
    private boolean holdsServiceFor(Database database) throws Exception {
        Field servicesField = ChangeLogHistoryServiceFactory.class.getDeclaredField("services");
        servicesField.setAccessible(true);
        Map<?, ?> services = (Map<?, ?>) servicesField.get(factory);
        return services.keySet().stream().anyMatch(key -> key == database);
    }

    private static class RecordingChangeLogHistoryService extends StandardChangeLogHistoryService {
        private int resetCount;

        @Override
        public void reset() {
            resetCount++;
            super.reset();
        }
    }
}
