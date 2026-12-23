package net.hugmesh.wikibff.db;

import liquibase.Contexts;
import liquibase.LabelExpression;
import liquibase.Liquibase;
import liquibase.database.Database;
import liquibase.database.DatabaseFactory;
import liquibase.database.jvm.JdbcConnection;
import liquibase.resource.ClassLoaderResourceAccessor;
import net.hugmesh.commons.testsupport.PostgresTestSupport;
import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Migration test for changelog {@code 008-wiki-published-copy.xml} (issue #39): the offline
 * snapshot packs a page's PUBLISHED copy, so a page that was already published when 008 runs
 * must come out of the migration with a copy, and a draft must come out without one.
 *
 * <p>The production changelog runs up to the {@code pre-published-copy} tag, the store is
 * seeded the way an older wiki-bff left it, and then the rest of the changelog runs.
 */
class PublishedCopyChangesetTest extends PostgresTestSupport {

    private static final String MASTER = "db/changelog/db.changelog-master.xml";
    private static final String TAG = "pre-published-copy";

    private static String freshDatabase() throws Exception {
        String admin = "jdbc:postgresql://" + POSTGRES.getHost() + ":" + POSTGRES.getFirstMappedPort()
                + "/" + POSTGRES.getDatabaseName();
        try (Connection c = DriverManager.getConnection(admin, POSTGRES.getUsername(), POSTGRES.getPassword());
             Statement s = c.createStatement()) {
            s.executeUpdate("CREATE DATABASE published_copy");
        }
        return "jdbc:postgresql://" + POSTGRES.getHost() + ":" + POSTGRES.getFirstMappedPort() + "/published_copy";
    }

    private static Connection open(String url) throws Exception {
        return DriverManager.getConnection(url, POSTGRES.getUsername(), POSTGRES.getPassword());
    }

    private static void runChangelog(String url, String toTag) throws Exception {
        try (Connection c = open(url)) {
            Database db = DatabaseFactory.getInstance().findCorrectDatabaseImplementation(new JdbcConnection(c));
            try (Liquibase lb = new Liquibase(MASTER, new ClassLoaderResourceAccessor(), db)) {
                if (toTag != null) {
                    lb.update(toTag, new Contexts(), new LabelExpression());
                } else {
                    lb.update(new Contexts(), new LabelExpression());
                }
            }
        }
    }

    private static String[] copyOf(Statement s, String slug) throws Exception {
        try (ResultSet rs = s.executeQuery(
                "SELECT published_title, published_html FROM wiki_page WHERE slug = '" + slug + "'")) {
            assertThat(rs.next()).isTrue();
            return new String[] {rs.getString(1), rs.getString(2)};
        }
    }

    @Test
    void alreadyPublishedPagesGetACopy_draftsDoNot() throws Exception {
        String url = freshDatabase();
        runChangelog(url, TAG);
        try (Connection c = open(url); Statement s = c.createStatement()) {
            s.executeUpdate("INSERT INTO wiki_page (domain, slug, title, content_markdown, content_html,"
                    + " author_subject, is_published, published_at)"
                    + " VALUES ('brandx', 'was-published', 'Live title', 'm', '<p>live</p>', 'sub', true, now())");
            s.executeUpdate("INSERT INTO wiki_page (domain, slug, title, content_markdown, content_html,"
                    + " author_subject) VALUES ('brandx', 'a-draft', 'Draft', 'm', '<p>draft</p>', 'sub')");
        }

        runChangelog(url, null);

        try (Connection c = open(url); Statement s = c.createStatement()) {
            assertThat(copyOf(s, "was-published")).containsExactly("Live title", "<p>live</p>");
            assertThat(copyOf(s, "a-draft")).containsExactly(null, null);
        }
    }
}
