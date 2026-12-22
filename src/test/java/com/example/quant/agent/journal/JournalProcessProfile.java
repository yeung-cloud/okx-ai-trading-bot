package com.example.quant.agent.journal;

import com.example.quant.auth.AuthUserContext;
import com.example.quant.config.TradingMode;
import com.example.quant.config.TradingProperties;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.util.HexFormat;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import org.h2.tools.Server;
import org.springframework.core.io.ClassPathResource;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Standalone integration profile. Two clean child JVMs race on the real journal schema.
 * A loopback-only H2 listener serves one ephemeral in-memory database and no other data.
 * No Spring application, external credentials, OKX gateway or actual order is involved.
 */
public final class JournalProcessProfile {
    private static final int ROUNDS = 50;
    private static final String OWNER = "simulated-owner";
    private static final String SYMBOL = "BTC-USDT-SWAP";
    private static final Map<String,Object> RISK = Map.of("estimatedLoss","2.1","price","55","stop","54");

    private static DecisionJournal journal(DriverManagerDataSource source) {
        return new DecisionJournal(new JdbcTemplate(source),new DataSourceTransactionManager(source),
                new ObjectMapper().findAndRegisterModules(),new TradingProperties(TradingMode.DEMO,true,60,false));
    }

    public static void main(String[] args) throws Exception {
        if (args.length == 1 && args[0].equals("worker")) {
            worker();
            return;
        }
        if (args.length != 0 || !"127.0.0.1".equals(System.getProperty("h2.bindAddress"))
                || !"127.0.0.1".equals(org.h2.engine.SysProperties.BIND_ADDRESS)) {
            throw new IllegalStateException("Requires a clean, loopback-only test JVM");
        }
        String db = UUID.randomUUID().toString();
        byte[] key = new byte[32];
        new SecureRandom().nextBytes(key);
        String credential = HexFormat.of().formatHex(key);
        var source = new DriverManagerDataSource("jdbc:h2:mem:sim_"+db+";MODE=MySQL;DATABASE_TO_LOWER=TRUE",
                "sim",credential);
        try (var keeper = source.getConnection()) {
            assertThat(keeper.getMetaData().getDatabaseProductName()).isEqualTo("H2");
            new ResourceDatabasePopulator(new ClassPathResource("db/migration/V87__decision_journal.sql")).execute(source);
            var jdbc = new JdbcTemplate(source);
            jdbc.execute("create table sim_profile_marker (marker varchar(36) primary key)");
            jdbc.update("insert into sim_profile_marker values (?)",db);
            var parent = journal(source);
            var server = Server.createTcpServer("-tcpPort","0","-tcpDaemon","-ifExists");
            try {
                server.start();
                AuthUserContext.setCurrentUsername(OWNER);
                for (int i=0;i<ROUNDS;i++) parent.prepare("SIM"+i,SYMBOL,"LONG",4L,"race",RISK);
                int first = 0, second = 0;
                try (var a = new Child(server.getPort(),db,credential);
                     var b = new Child(server.getPort(),db,credential)) {
                    assertThat(a.read()).isEqualTo("READY");
                    assertThat(b.read()).isEqualTo("READY");
                    for (int i=0;i<ROUNDS;i++) {
                        var leader = i%2==0 ? a:b;
                        var other = leader == a ? b:a;
                        leader.input.println(i);
                        other.input.println(i);
                        int left = Integer.parseInt(a.read()), right = Integer.parseInt(b.read());
                        assertThat(left).isIn(0,1);
                        assertThat(right).isIn(0,1);
                        assertThat(left+right).isOne();
                        first+=left;
                        second+=right;
                    }
                    a.finish();
                    b.finish();
                }
                assertThat(jdbc.queryForObject("select count(*) from quant_decision_event where stage='PREPARED'",
                        Integer.class)).isEqualTo(ROUNDS);
                assertThat(jdbc.queryForObject("select count(*) from quant_decision_event where stage='AUTHORIZED'",
                        Integer.class)).isEqualTo(ROUNDS);
                assertThat(jdbc.queryForObject("""
                        select count(distinct submission_id) from quant_decision_event
                        where stage='AUTHORIZED' and owner_name=? and venue='DEMO' and inst_id=?
                        """,Integer.class,OWNER,SYMBOL)).isEqualTo(ROUNDS);
                System.out.printf("SIMULATED_H2 processes=2 intents=%d claims=%d left=%d right=%d unique=%d rejected=%d externalOrders=0%n",
                        ROUNDS,ROUNDS*2,first,second,ROUNDS,ROUNDS);
            } finally {
                AuthUserContext.clear();
                parent.shutdown();
                server.stop();
            }
            assertThat(server.isRunning(false)).isFalse();
        }
    }

    private static void worker() throws Exception {
        var in = new BufferedReader(new InputStreamReader(System.in,StandardCharsets.UTF_8));
        int port = Integer.parseInt(in.readLine());
        String db = UUID.fromString(in.readLine()).toString();
        var source = new DriverManagerDataSource("jdbc:h2:tcp://127.0.0.1:"+port+"/mem:sim_"+db+
                ";IFEXISTS=TRUE","sim",in.readLine());
        assertThat(new JdbcTemplate(source).queryForObject("select marker from sim_profile_marker",String.class))
                .isEqualTo(db);
        var journal = journal(source);
        try {
            AuthUserContext.setCurrentUsername(OWNER);
            System.out.println("READY");
            for (int i=0;i<ROUNDS;i++) {
                assertThat(Integer.parseInt(in.readLine())).isEqualTo(i);
                try {
                    journal.authorize(Map.of("instId",SYMBOL,"clOrdId","SIM"+i,"side","buy","sz","2"),RISK);
                    System.out.println("1");
                } catch (IllegalStateException duplicate) {
                    if (!(duplicate.getCause() instanceof DuplicateKeyException)) throw duplicate;
                    System.out.println("0");
                }
            }
        } finally {
            AuthUserContext.clear();
            journal.shutdown();
        }
    }

    private static final class Child implements AutoCloseable {
        private final Process process;
        private final PrintWriter input;
        private final BufferedReader output;

        Child(int port,String db,String credential) throws Exception {
            var builder = new ProcessBuilder(Path.of(System.getProperty("java.home"),"bin","java").toString(),
                    "-Xmx192m","-XX:-UsePerfData","-Dh2.bindAddress=127.0.0.1",
                    "-Djava.io.tmpdir="+System.getProperty("java.io.tmpdir"),
                    "-cp",System.getProperty("java.class.path"),JournalProcessProfile.class.getName(),"worker");
            builder.environment().clear();
            builder.redirectError(ProcessBuilder.Redirect.INHERIT);
            process = builder.start();
            input = new PrintWriter(process.getOutputStream(),true,StandardCharsets.UTF_8);
            output = process.inputReader(StandardCharsets.UTF_8);
            input.println(port);
            input.println(db);
            input.println(credential);
        }

        String read() throws Exception {
            long start = System.nanoTime();
            while (!output.ready()) {
                if (!process.isAlive() || System.nanoTime()-start>TimeUnit.SECONDS.toNanos(15))
                    throw new AssertionError("Interrupted isolated child");
                Thread.sleep(1);
            }
            return output.readLine();
        }

        void finish() throws Exception {
            assertThat(process.waitFor(15,TimeUnit.SECONDS)).isTrue();
            assertThat(process.exitValue()).isZero();
        }

        @Override public void close() throws Exception {
            try { input.close(); output.close(); }
            finally {
                if (process.isAlive()) {
                    process.destroyForcibly();
                    if (!process.waitFor(5,TimeUnit.SECONDS)) throw new AssertionError("isolated child still running");
                }
            }
        }
    }
}
