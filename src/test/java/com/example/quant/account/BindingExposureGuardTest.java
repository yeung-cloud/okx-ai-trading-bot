package com.example.quant.account;

import com.example.quant.account.dto.OkxAccountBindRequest;
import com.example.quant.agent.platform.SingleSymbolAccountLock;
import com.example.quant.auth.AuthUserContext;
import com.example.quant.config.TradingMode;
import com.example.quant.config.TradingProperties;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.Base64;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Supplier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

/** Synthetic, case-insensitive, per-test memory database. No Spring profile or application datasource. */
class BindingExposureGuardTest {
    private final JdbcTemplate db = new JdbcTemplate(new DriverManagerDataSource(
            "jdbc:h2:mem:binding_" + UUID.randomUUID() + ";MODE=MySQL;IGNORECASE=TRUE;DB_CLOSE_DELAY=-1", "sa", ""));
    private final OkxCredentialCodec codec = new AesGcmOkxCredentialCodec(
            Base64.getEncoder().encodeToString(new byte[32]));
    private final ApplicationEventPublisher events = mock(ApplicationEventPublisher.class);
    private final SingleSymbolAccountLock lock = mock(SingleSymbolAccountLock.class);
    private OkxAccountBindingService service;

    @BeforeEach void setup() {
        db.execute("create table quant_okx_credential(id bigint auto_increment primary key,user_name varchar(128),"
                + "active boolean,api_key_encoded varchar(2048))");
        db.execute("create table pending_order_state(user_name varchar, exchange_mode varchar, status varchar, "
                + "external_order_id varchar, submitted_at timestamp, expire_at timestamp)");
        db.execute("create table close_position_record(user_name varchar, exchange_mode varchar, status varchar)");
        db.execute("create table exchange_position_state(user_name varchar, exchange_mode varchar, ownership varchar, size_value decimal)");
        db.execute("create table quant_trading_agent(user_name varchar, run_mode varchar, archived_exchange_mode varchar,"
                + "pending_entry_json varchar, active_position_side varchar, active_order_id varchar, active_contract_size decimal)");
        db.execute("create table single_symbol_trade_record(id bigint auto_increment primary key,user_name varchar,"
                + "exchange_mode varchar, status varchar, order_id varchar, symbol varchar, direction varchar, closed_at timestamp,"
                + "attached_algo_id varchar, attachment_terminal boolean default false)");
        db.execute("create table single_symbol_protection_leg(trade_id bigint, terminal boolean, exchange_order_id varchar)");
        db.execute("create table trade_order(user_name varchar,exchange_mode varchar,status varchar,fill_facts_pending boolean,"
                + "pnl_completeness varchar, trade_plan_id varchar, pending_order_id varchar, okx_ord_id varchar,"
                + "inst_id varchar, order_role varchar, side varchar, pos_side varchar, reduce_only boolean)");
        doAnswer(invocation -> invocation.<Supplier<?>>getArgument(1).get()).when(lock).run(anyString(), any());
        service = bindings(TradingMode.DEMO);
    }

    @AfterEach void close() { db.execute("SHUTDOWN"); }

    private OkxAccountBindingService bindings(TradingMode mode) {
        var binding = new OkxAccountBindingService(new TradingProperties(mode, true, 60, false),
                new TestStore(), codec, lock, new BindingExposureGuard(db, codec, new ObjectMapper()));
        binding.configureEventPublisher(events);
        return binding;
    }

    private void bind(String key) {
        AuthUserContext.runAs("alice", () -> service.bind(new OkxAccountBindRequest(key, "fixture", "fixture")));
    }

    private void blocked(String key) {
        clearInvocations(events);
        assertThatThrownBy(() -> bind(key)).isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("绑定未变更").hasMessageNotContaining(key).hasNoCause();
        verifyNoInteractions(events);
    }

    @Test void unbindCannotBypassExposureAndOnlyTheLatestIdentityCanBeRestored() {
        bind("same-alpha-tail");
        bind("same-beta-tail");
        db.update("insert into exchange_position_state values('alice','DEMO','UNMANAGED',-1)");
        blocked("same-alpha-tail");
        bind("same-beta-tail");
        verify(events).publishEvent(new OkxAccountBoundEvent("alice"));
        AuthUserContext.runAs("alice", () -> assertThat(service.unbind().bound()).isFalse());
        verify(events).publishEvent(new OkxAccountUnboundEvent("alice"));
        service = bindings(TradingMode.DEMO);
        blocked("same-alpha-tail");
        assertThat(new TestStore().findActive("alice")).isEmpty();
        bind("  same-beta-tail  ");
        verify(events).publishEvent(new OkxAccountBoundEvent("alice"));
        assertThat(new TestStore().findActive("alice")).isPresent();
        db.update("update exchange_position_state set ownership='CLOSED',size_value=0");
        bind("same-alpha-tail");
    }

    @Test void missingCorruptOrAmbiguousAuthorityCannotApproveAnExposedOwner() {
        db.update("insert into pending_order_state(user_name,exchange_mode,status) values('alice','LIVE','SUBMITTING')");
        service = bindings(TradingMode.LIVE);
        blocked("replacement");
        db.update("insert into quant_okx_credential(user_name,active,api_key_encoded) values('alice',false,'v1:malformed')");
        blocked("replacement");
        db.update("insert into quant_okx_credential(user_name,active,api_key_encoded) values('alice',true,?)",codec.encode("first"));
        db.update("insert into quant_okx_credential(user_name,active,api_key_encoded) values('alice',true,?)",codec.encode("second"));
        blocked("second");
    }

    @Test void exactOwnerAndVenueExcludeAnotherUserEvenUnderCaseInsensitiveCollation() {
        bind("first");
        db.update("insert into exchange_position_state values('Alice','DEMO','MANAGED',1),('alice','LIVE','UNMANAGED',1)");
        db.update("insert into quant_trading_agent values('alice','AUTO','LIVE',null,'long','O',1),"
                + "('alice','AUTO',null,'{\"exchangeMode\":\"LIVE\"}',null,null,null)");
        db.update("insert into trade_order(user_name,exchange_mode,status) values('bob','DEMO','OPEN')");
        db.update("insert into pending_order_state(user_name,exchange_mode,status) values('alice','LIVE','ACTIVE')");
        bind("second");
        db.update("insert into quant_okx_credential(user_name,active,api_key_encoded) values('Alice',true,?)",codec.encode("first"));
        db.update("insert into exchange_position_state values('alice','DEMO','MANAGED',1)");
        blocked("first");
        bind("second");
    }

    @ParameterizedTest
    @ValueSource(strings={"SUBMITTING","SUBMITTED","BUDGET_RESERVED","CONFIRMING","CONFIRMED","PENDING_CONFIRM",
            "PROTECTION_FAILED","PROTECTION_SUBMITTED","ACTIVE","UNKNOWN_SUBMIT_STATUS","CLOSED_RECONCILING","FUTURE_STATE"})
    void pendingOrdersRemainTiedToTheSubmittingAuthority(String status) {
        bind("first");
        db.update("insert into pending_order_state(user_name,exchange_mode,status) values('alice','DEMO',?)",status);
        blocked("other");
    }

    @Test void rejectedWithAnExchangeAcknowledgementNeedsReconciliation() {
        bind("first");
        db.update("insert into pending_order_state(user_name,exchange_mode,status,external_order_id)"
                + " values('alice','UNKNOWN','REJECTED','accepted')");
        blocked("other");
    }

    @ParameterizedTest
    @ValueSource(strings={"CLOSE_SUBMIT_UNKNOWN","CLOSE_SUBMITTING","CLOSE_SUBMITTED","CLOSED_RECONCILING","EMERGENCY_ATTENTION_REQUIRED"})
    void unresolvedCloseNeedsOriginalAuthority(String status) {
        bind("first");
        db.update("insert into close_position_record values('alice','DEMO',?)",status);
        blocked("other");
    }

    @ParameterizedTest
    @ValueSource(strings={"OPEN","SUBMITTED","PARTIALLY_FILLED","PROTECTION_SUBMITTED","PROTECTION_CANCEL_FAILED",
            "UNKNOWN_SUBMIT_STATUS","ALGO_PARTIALLY_EFFECTIVE","RECONCILING","EMERGENCY_ATTENTION_REQUIRED","NEW_UNKNOWN"})
    void exchangeOrdersIncludingReduceOnlyAndUnknownStatesNeedReconciliation(String status) {
        bind("first");
        db.update("insert into trade_order(user_name,exchange_mode,status,reduce_only) values('alice','DEMO',?,true)",status);
        blocked("other");
    }

    @Test void pendingFillsCannotBeAttributedToANewAccount() {
        bind("first");
        db.update("insert into trade_order(user_name,exchange_mode,status,fill_facts_pending) values('alice','DEMO','FILLED',true)");
        blocked("other");
    }

    @Test void activePositionAndMakerIntentAreIndependentOfAgentRunningState() {
        bind("first");
        db.update("insert into quant_trading_agent values('alice','AUTO',null,'{\"exchangeMode\":\"DEMO\",\"makerPrice\":12}',null,null,null)");
        blocked("other");
        db.update("update quant_trading_agent set pending_entry_json='bad'");
        blocked("other");
        db.update("update quant_trading_agent set pending_entry_json=null,active_position_side='short'");
        blocked("other");
        db.update("update quant_trading_agent set active_position_side=null,active_contract_size=1");
        blocked("other");
    }

    @Test void retiredTradeWithAnOutstandingLegIsNotFlat() {
        bind("first");
        db.update("insert into single_symbol_trade_record(user_name,exchange_mode,status,order_id) values('alice',null,'OPEN','entry')");
        blocked("other");
        db.update("update single_symbol_trade_record set status='CLOSED',closed_at=current_timestamp");
        db.update("insert into single_symbol_protection_leg values(1,false,'exit')");
        blocked("other");
        db.update("update single_symbol_protection_leg set terminal=true");
        bind("other");
    }

    @Test void aSettledFixedSymbolOrderOnlyExemptsItsOwnHistoricalOrderProjection() {
        bind("first");
        db.update("insert into single_symbol_trade_record(user_name,exchange_mode,status,order_id,symbol,direction,closed_at)"
                + " values('alice','DEMO','CLOSED','entry','BTC','LONG',current_timestamp)");
        db.update("insert into trade_order(user_name,exchange_mode,status,okx_ord_id,inst_id,order_role,side,pos_side,reduce_only)"
                + " values('alice','DEMO','RECONCILING','entry','BTC','ENTRY','buy','long',false)");
        bind("other");
        db.update("update trade_order set okx_ord_id='unrelated'");
        blocked("first");
    }

    @Test void paperAndFinalizedHistoryCannotBlockOrdinaryChanges() {
        db.update("insert into quant_trading_agent values('alice','PAPER',null,'{}','long','PAPER-1',1),"
                + "('alice','AUTO',null,'',null,null,0)");
        db.update("insert into single_symbol_trade_record(user_name,exchange_mode,status,order_id) "
                + "values('alice',null,'OPEN','PAPER-2'),('alice','DEMO','CLOSED','entry')");
        db.update("insert into exchange_position_state values('alice','DEMO','CLOSED',0),('alice','DEMO','MANAGED',0)");
        db.update("insert into close_position_record values('alice','DEMO','CLOSED'),('alice','DEMO','CLOSE_REJECTED')");
        for (String status : new String[]{"CANCELLED","FAILED","CLOSED","ENTRY_TIMEOUT_CANCELLED","EXPIRED","REJECTED"})
            db.update("insert into pending_order_state(user_name,exchange_mode,status) values('alice','DEMO',?)",status);
        db.update("insert into pending_order_state(user_name,exchange_mode,status,expire_at)"
                + " values('alice','DEMO','PENDING_CONFIRM',timestamp '2000-01-01 00:00:00')");
        for (String status : new String[]{"CANCELED","FILLED","PARTIALLY_FILLED_CANCELED","FAILED","INVALID","INACTIVE","REJECTED","ALGO_EFFECTIVE"})
            db.update("insert into trade_order(user_name,exchange_mode,status,pnl_completeness) values('alice','DEMO',?,'COMPLETE')",status);
        bind("first");
        bind("other");
        verify(events,times(2)).publishEvent(new OkxAccountBoundEvent("alice"));
    }

    // Emulates JpaOkxCredentialStore's append and soft revocation without storing any signing secret.
    private class TestStore implements OkxCredentialStore {
        public Optional<StoredOkxCredential> findActive(String owner) {
            return db.query("select user_name,api_key_encoded from quant_okx_credential where active=true and user_name=?",
                    rs -> {
                        while (rs.next()) if (owner.equals(rs.getString(1)))
                            return Optional.of(new StoredOkxCredential(rs.getString(2),null,null,"****"));
                        return Optional.<StoredOkxCredential>empty();
                    },owner);
        }
        public void saveActive(String owner, StoredOkxCredential credential) {
            deleteActive(owner);
            db.update("insert into quant_okx_credential(user_name,active,api_key_encoded) values(?,true,?)",
                    owner,credential.encodedApiKey());
        }
        public void deleteActive(String owner) {
            db.update("update quant_okx_credential set active=false where user_name=? and active=true",owner);
        }
    }
}
