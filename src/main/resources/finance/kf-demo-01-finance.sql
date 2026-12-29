-- KF-DEMO-01 — autoridade financeira L6 (base dedicada, separada da aplicação, do piloto e da autoridade R-4).
--
-- Corre como dono da base (papel kf_fin_owner), uma única vez, ao constituir a autoridade. A aplicação liga-se com o
-- papel kf_fin_app, que não tem privilégio sobre as tabelas: só executa as funções fin.reserve, fin.settle, fin.fail,
-- fin.status e fin.identity. O tecto, os limites e os preços ficam aqui, fora do alcance da aplicação.
--
-- Regras:
--   * reserva preventiva do custo máximo admissível de cada tentativa, antes do envio;
--   * bloqueio do envelope (SELECT ... FOR UPDATE) em cada reserva: pedidos concorrentes são serializados;
--   * comprometido = liquidadas (custo real) + reservas por liquidar (valor reservado) + custos desconhecidos (pior
--     caso absoluto: janela de contexto + max_tokens) + excessos facturados apurados na reconciliação;
--   * recusa antes de ultrapassar o tecto, o número de pedidos ou os limites de tokens;
--   * liquidação acima do reservado, ou modelo diferente do reservado, dispara o envelope (bloqueio até decisão);
--   * reconciliação com a facturação do fornecedor por período, com diferença registada.

CREATE SCHEMA IF NOT EXISTS fin;
REVOKE ALL ON SCHEMA fin FROM PUBLIC;

CREATE TABLE fin.envelope (
    id                 text PRIMARY KEY,
    cap_usd            numeric(20, 12) NOT NULL CHECK (cap_usd > 0),
    max_requests       integer        NOT NULL CHECK (max_requests > 0),
    max_input_tokens   integer        NOT NULL CHECK (max_input_tokens > 0),
    max_output_tokens  integer        NOT NULL CHECK (max_output_tokens > 0),
    -- Margem que nenhuma reserva pode ocupar: absorve um eventual excesso de uma tentativa em curso sobre a reserva
    -- (que dispara o envelope) sem ultrapassar o tecto.
    safety_margin_usd  numeric(20, 12) NOT NULL CHECK (safety_margin_usd >= 0),
    -- Tentativas por liquidar em simultâneo: limita o excesso possível antes do disparo.
    max_in_flight      integer        NOT NULL CHECK (max_in_flight > 0),
    tripped_reason     text,
    created_at         timestamptz    NOT NULL DEFAULT now(),
    -- Envelope autorizado pela ordem de 29/12/2026: 40 USD exactos, limite rígido.
    CONSTRAINT kf_demo01_cap CHECK (id <> 'KF-DEMO-01' OR cap_usd = 40.00)
);

CREATE TABLE fin.price (
    provider              text           NOT NULL,
    model                 text           NOT NULL,
    -- Seis casas no máximo, recusando (nunca arredondando) mais: tokens inteiros × preço / 10^6 cabe então
    -- exactamente nas 12 casas dos montantes.
    input_usd_per_mtok    numeric NOT NULL CHECK (input_usd_per_mtok > 0
                                                  AND input_usd_per_mtok = round(input_usd_per_mtok, 6)),
    output_usd_per_mtok   numeric NOT NULL CHECK (output_usd_per_mtok > 0
                                                  AND output_usd_per_mtok = round(output_usd_per_mtok, 6)),
    -- Janela de contexto do modelo (tokens de entrada aceites pelo fornecedor numa chamada): limite que não depende
    -- da tokenização. Com max_tokens, dá o custo máximo absoluto de uma tentativa sem ferramentas.
    context_window_tokens integer        NOT NULL CHECK (context_window_tokens > 0),
    source                text           NOT NULL,
    PRIMARY KEY (provider, model)
);

CREATE TABLE fin.entry (
    id                 uuid PRIMARY KEY,
    envelope_id        text           NOT NULL REFERENCES fin.envelope (id),
    provider           text           NOT NULL,
    model              text           NOT NULL,
    purpose            text           NOT NULL,
    max_input_tokens   integer        NOT NULL,
    max_output_tokens  integer        NOT NULL,
    reserved_usd       numeric(20, 12) NOT NULL,
    status             text           NOT NULL CHECK (status IN ('RESERVED', 'SETTLED', 'FAILED')),
    input_tokens       bigint,
    output_tokens      bigint,
    model_reported     text,
    charged_usd        numeric(20, 12),
    detail             text,
    reserved_at        timestamptz    NOT NULL DEFAULT clock_timestamp(),
    closed_at          timestamptz,
    reconciliation_id  uuid
);
CREATE INDEX entry_envelope_idx ON fin.entry (envelope_id, reserved_at);

CREATE TABLE fin.reconciliation (
    id              uuid PRIMARY KEY,
    envelope_id     text           NOT NULL REFERENCES fin.envelope (id),
    period_from     timestamptz    NOT NULL,
    period_to       timestamptz    NOT NULL CHECK (period_to > period_from),
    billed_usd      numeric(20, 12) NOT NULL CHECK (billed_usd >= 0),
    ledger_usd      numeric(20, 12) NOT NULL,
    unsettled       integer        NOT NULL,
    difference_usd  numeric(20, 12) NOT NULL,
    -- Excesso facturado sobre o registado: passa a contar no comprometido.
    adjustment_usd  numeric(20, 12) NOT NULL CHECK (adjustment_usd >= 0),
    source          text           NOT NULL,
    recorded_at     timestamptz    NOT NULL DEFAULT now()
);

-- Envelope, preços e reconciliações são imutáveis depois de escritos (só o disparo do envelope muda).
CREATE FUNCTION fin.forbid_change() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    RAISE EXCEPTION 'KF_FIN_IMMUTABLE: % de fin.% não é permitido', TG_OP, TG_TABLE_NAME;
END $$;
-- No envelope, só o disparo (tripped_reason de nulo para um motivo) é permitido; tudo o resto é imutável.
CREATE FUNCTION fin.envelope_only_trip() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF TG_OP = 'UPDATE' THEN
        IF NEW.id = OLD.id AND NEW.cap_usd = OLD.cap_usd AND NEW.max_requests = OLD.max_requests
           AND NEW.max_input_tokens = OLD.max_input_tokens AND NEW.max_output_tokens = OLD.max_output_tokens
           AND NEW.safety_margin_usd = OLD.safety_margin_usd AND NEW.max_in_flight = OLD.max_in_flight
           AND NEW.created_at = OLD.created_at AND OLD.tripped_reason IS NULL AND NEW.tripped_reason IS NOT NULL THEN
            RETURN NEW;
        END IF;
    END IF;
    RAISE EXCEPTION 'KF_FIN_IMMUTABLE: % de fin.envelope não é permitido', TG_OP;
END $$;
-- Na autoridade real (base kf_demo01_finance) só existe o envelope autorizado: nenhum outro pode ser criado, e
-- nenhuma configuração da aplicação pode apontar para um envelope com outro saldo.
CREATE FUNCTION fin.only_authorized_envelope() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF current_database() = 'kf_demo01_finance' AND NEW.id <> 'KF-DEMO-01' THEN
        RAISE EXCEPTION 'KF_FIN_ENVELOPE_NOT_AUTHORIZED: só o envelope KF-DEMO-01 existe nesta autoridade';
    END IF;
    RETURN NEW;
END $$;
CREATE TRIGGER envelope_only_authorized BEFORE INSERT ON fin.envelope
    FOR EACH ROW EXECUTE FUNCTION fin.only_authorized_envelope();
CREATE TRIGGER envelope_immutable BEFORE UPDATE OR DELETE ON fin.envelope
    FOR EACH ROW EXECUTE FUNCTION fin.envelope_only_trip();
CREATE TRIGGER price_immutable BEFORE UPDATE OR DELETE ON fin.price
    FOR EACH ROW EXECUTE FUNCTION fin.forbid_change();
CREATE TRIGGER reconciliation_immutable BEFORE UPDATE OR DELETE ON fin.reconciliation
    FOR EACH ROW EXECUTE FUNCTION fin.forbid_change();
CREATE FUNCTION fin.forbid_entry_delete() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    RAISE EXCEPTION 'KF_FIN_IMMUTABLE: DELETE de fin.entry não é permitido';
END $$;
CREATE TRIGGER entry_no_delete BEFORE DELETE ON fin.entry
    FOR EACH ROW EXECUTE FUNCTION fin.forbid_entry_delete();
-- Entradas: só RESERVED -> SETTLED/FAILED (uma vez), e a associação a uma reconciliação (uma vez); o resto é imutável.
CREATE FUNCTION fin.entry_transitions() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF NEW.id <> OLD.id OR NEW.envelope_id <> OLD.envelope_id OR NEW.provider <> OLD.provider
       OR NEW.model <> OLD.model OR NEW.purpose <> OLD.purpose OR NEW.max_input_tokens <> OLD.max_input_tokens
       OR NEW.max_output_tokens <> OLD.max_output_tokens OR NEW.reserved_usd <> OLD.reserved_usd
       OR NEW.reserved_at <> OLD.reserved_at THEN
        RAISE EXCEPTION 'KF_FIN_IMMUTABLE: dados da reserva % não podem mudar', OLD.id;
    END IF;
    IF OLD.status = 'RESERVED' AND NEW.status IN ('SETTLED', 'FAILED') AND NEW.reconciliation_id IS NULL THEN
        RETURN NEW;
    END IF;
    IF OLD.status <> 'RESERVED' AND NEW.status = OLD.status AND OLD.reconciliation_id IS NULL
       AND NEW.reconciliation_id IS NOT NULL
       AND NEW.input_tokens IS NOT DISTINCT FROM OLD.input_tokens
       AND NEW.output_tokens IS NOT DISTINCT FROM OLD.output_tokens
       AND NEW.model_reported IS NOT DISTINCT FROM OLD.model_reported
       AND NEW.charged_usd IS NOT DISTINCT FROM OLD.charged_usd
       AND NEW.detail IS NOT DISTINCT FROM OLD.detail AND NEW.closed_at IS NOT DISTINCT FROM OLD.closed_at THEN
        RETURN NEW;
    END IF;
    RAISE EXCEPTION 'KF_FIN_IMMUTABLE: transição %→% da reserva % não é permitida', OLD.status, NEW.status, OLD.id;
END $$;
CREATE TRIGGER entry_transitions BEFORE UPDATE ON fin.entry
    FOR EACH ROW EXECUTE FUNCTION fin.entry_transitions();
CREATE FUNCTION fin.forbid_truncate() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    RAISE EXCEPTION 'KF_FIN_IMMUTABLE: TRUNCATE de fin.% não é permitido', TG_TABLE_NAME;
END $$;
CREATE TRIGGER envelope_no_truncate BEFORE TRUNCATE ON fin.envelope EXECUTE FUNCTION fin.forbid_truncate();
CREATE TRIGGER price_no_truncate BEFORE TRUNCATE ON fin.price EXECUTE FUNCTION fin.forbid_truncate();
CREATE TRIGGER entry_no_truncate BEFORE TRUNCATE ON fin.entry EXECUTE FUNCTION fin.forbid_truncate();
CREATE TRIGGER reconciliation_no_truncate BEFORE TRUNCATE ON fin.reconciliation
    EXECUTE FUNCTION fin.forbid_truncate();

-- Valor comprometido do envelope: tudo o que pode ter sido ou vir a ser facturado.
CREATE FUNCTION fin.committed(p_envelope text) RETURNS numeric LANGUAGE sql STABLE AS $$
    SELECT COALESCE((SELECT SUM(CASE WHEN status = 'RESERVED' THEN reserved_usd ELSE charged_usd END)
                     FROM fin.entry WHERE envelope_id = p_envelope), 0)
         + COALESCE((SELECT SUM(adjustment_usd) FROM fin.reconciliation WHERE envelope_id = p_envelope), 0)
$$;

CREATE FUNCTION fin.cost(p_provider text, p_model text, p_in bigint, p_out bigint) RETURNS numeric
LANGUAGE plpgsql STABLE AS $$
DECLARE pr fin.price;
BEGIN
    SELECT * INTO pr FROM fin.price WHERE provider = p_provider AND model = p_model;
    IF NOT FOUND THEN
        RAISE EXCEPTION 'KF_FIN_UNKNOWN_MODEL: sem preço para %/%', p_provider, p_model;
    END IF;
    -- Sem arredondamento: tokens inteiros × preço com 6 casas / 10^6 cabe exactamente em 12 casas.
    RETURN (p_in * pr.input_usd_per_mtok + p_out * pr.output_usd_per_mtok) / 1000000;
END $$;

CREATE FUNCTION fin.identity() RETURNS TABLE (database text, envelope_id text, cap_usd numeric)
LANGUAGE sql STABLE SECURITY DEFINER SET search_path = fin, pg_temp AS $$
    SELECT current_database()::text, e.id, e.cap_usd FROM fin.envelope e ORDER BY e.id
$$;

CREATE FUNCTION fin.reserve(p_envelope text, p_provider text, p_model text, p_max_input_tokens integer,
                            p_max_output_tokens integer, p_purpose text)
RETURNS TABLE (reservation_id uuid, reserved_usd numeric, committed_usd numeric, cap_usd numeric)
LANGUAGE plpgsql SECURITY DEFINER SET search_path = fin, pg_temp AS $$
DECLARE
    env fin.envelope;
    used integer;
    amount numeric;
    total numeric;
    worst integer;
    rid uuid := gen_random_uuid();
BEGIN
    SELECT * INTO env FROM fin.envelope WHERE id = p_envelope FOR UPDATE;
    IF NOT FOUND THEN
        RAISE EXCEPTION 'KF_FIN_NO_ENVELOPE: envelope % inexistente', p_envelope;
    END IF;
    IF env.tripped_reason IS NOT NULL THEN
        RAISE EXCEPTION 'KF_FIN_TRIPPED: envelope % bloqueado: %', p_envelope, env.tripped_reason;
    END IF;
    IF p_purpose IS NULL OR btrim(p_purpose) = '' THEN
        RAISE EXCEPTION 'KF_FIN_NO_PURPOSE: finalidade obrigatória';
    END IF;
    IF p_max_input_tokens IS NULL OR p_max_input_tokens <= 0 OR p_max_input_tokens > env.max_input_tokens THEN
        RAISE EXCEPTION 'KF_FIN_INPUT_LIMIT: % tokens de entrada (máximo %)', p_max_input_tokens, env.max_input_tokens;
    END IF;
    IF p_max_output_tokens IS NULL OR p_max_output_tokens <= 0 OR p_max_output_tokens > env.max_output_tokens THEN
        RAISE EXCEPTION 'KF_FIN_OUTPUT_LIMIT: % tokens de saída (máximo %)', p_max_output_tokens, env.max_output_tokens;
    END IF;
    SELECT count(*) INTO used FROM fin.entry WHERE envelope_id = p_envelope;
    IF used >= env.max_requests THEN
        RAISE EXCEPTION 'KF_FIN_REQUEST_LIMIT: % pedidos (máximo %)', used, env.max_requests;
    END IF;
    SELECT count(*) INTO used FROM fin.entry WHERE envelope_id = p_envelope AND status = 'RESERVED';
    IF used >= env.max_in_flight THEN
        RAISE EXCEPTION 'KF_FIN_IN_FLIGHT: % tentativas por liquidar (máximo %)', used, env.max_in_flight;
    END IF;
    -- Margem suficiente: cobre, para todas as tentativas em simultâneo, o pior caso absoluto (janela de contexto
    -- inteira + max_tokens), mesmo que a estimativa da entrada falhe.
    SELECT pr.context_window_tokens INTO worst FROM fin.price pr WHERE pr.provider = p_provider AND pr.model = p_model;
    IF NOT FOUND THEN
        RAISE EXCEPTION 'KF_FIN_UNKNOWN_MODEL: sem preço para %/%', p_provider, p_model;
    END IF;
    IF env.safety_margin_usd < env.max_in_flight * fin.cost(p_provider, p_model, worst, env.max_output_tokens) THEN
        RAISE EXCEPTION 'KF_FIN_MARGIN: margem % insuficiente para % tentativas no pior caso de %/%',
            env.safety_margin_usd, env.max_in_flight, p_provider, p_model;
    END IF;
    amount := fin.cost(p_provider, p_model, p_max_input_tokens, p_max_output_tokens);
    total := fin.committed(p_envelope);
    IF total + amount > env.cap_usd - env.safety_margin_usd THEN
        RAISE EXCEPTION 'KF_FIN_CAP: comprometido % + reserva % ultrapassaria o tecto % menos a margem %',
            total, amount, env.cap_usd, env.safety_margin_usd;
    END IF;
    INSERT INTO fin.entry (id, envelope_id, provider, model, purpose, max_input_tokens, max_output_tokens,
                           reserved_usd, status)
    VALUES (rid, p_envelope, p_provider, p_model, p_purpose, p_max_input_tokens, p_max_output_tokens, amount,
            'RESERVED');
    RETURN QUERY SELECT rid, amount, total + amount, env.cap_usd;
END $$;

CREATE FUNCTION fin.settle(p_reservation uuid, p_input_tokens bigint, p_output_tokens bigint, p_model_reported text)
RETURNS numeric LANGUAGE plpgsql SECURITY DEFINER SET search_path = fin, pg_temp AS $$
DECLARE
    e fin.entry;
    env fin.envelope;
    actual numeric;
    trip text;
BEGIN
    SELECT * INTO e FROM fin.entry WHERE id = p_reservation FOR UPDATE;
    IF NOT FOUND THEN
        RAISE EXCEPTION 'KF_FIN_NO_RESERVATION: %', p_reservation;
    END IF;
    IF e.status <> 'RESERVED' THEN
        RAISE EXCEPTION 'KF_FIN_CLOSED: reserva % já está %', p_reservation, e.status;
    END IF;
    SELECT * INTO env FROM fin.envelope WHERE id = e.envelope_id FOR UPDATE;
    IF p_input_tokens IS NULL OR p_output_tokens IS NULL OR p_input_tokens < 0 OR p_output_tokens < 0 THEN
        -- Sem contagem do fornecedor: custo desconhecido, cobrado pelo pior caso absoluto.
        UPDATE fin.entry SET status = 'FAILED', charged_usd = fin.worst_case(e), closed_at = clock_timestamp(),
               detail = 'liquidação sem contagem de tokens' WHERE id = e.id;
        RETURN fin.worst_case(e);
    END IF;
    actual := fin.cost(e.provider, e.model, p_input_tokens, p_output_tokens);
    IF p_input_tokens > e.max_input_tokens OR p_output_tokens > e.max_output_tokens OR actual > e.reserved_usd THEN
        trip := format('liquidação %s acima da reserva %s (reserva %s)', actual, e.reserved_usd, e.id);
    ELSIF p_model_reported IS NULL OR p_model_reported <> e.model THEN
        trip := format('modelo reportado %s diferente do reservado %s (reserva %s)', p_model_reported, e.model, e.id);
    END IF;
    UPDATE fin.entry SET status = 'SETTLED', input_tokens = p_input_tokens, output_tokens = p_output_tokens,
           model_reported = p_model_reported, charged_usd = actual,
           closed_at = clock_timestamp(), detail = trip WHERE id = e.id;
    IF trip IS NOT NULL AND env.tripped_reason IS NULL THEN
        UPDATE fin.envelope SET tripped_reason = trip WHERE id = env.id;
    END IF;
    RETURN actual;
END $$;

-- Custo desconhecido (falha do envio, ou resposta sem contagem): cobrado pelo pior caso absoluto da tentativa — janela
-- de contexto inteira + max_tokens reservado —, não pela estimativa. Assim nenhuma sequência de custos desconhecidos
-- pode acumular subavaliação; a reconciliação só pode acrescentar, nunca devolver.
CREATE FUNCTION fin.worst_case(p_entry fin.entry) RETURNS numeric
LANGUAGE plpgsql STABLE SET search_path = fin, pg_temp AS $$
DECLARE pr fin.price;
BEGIN
    SELECT * INTO pr FROM fin.price WHERE provider = p_entry.provider AND model = p_entry.model;
    IF NOT FOUND THEN
        RAISE EXCEPTION 'KF_FIN_UNKNOWN_MODEL: sem preço para %/%', p_entry.provider, p_entry.model;
    END IF;
    RETURN GREATEST(p_entry.reserved_usd,
                    fin.cost(p_entry.provider, p_entry.model, pr.context_window_tokens, p_entry.max_output_tokens));
END $$;

CREATE FUNCTION fin.fail(p_reservation uuid, p_detail text) RETURNS numeric
LANGUAGE plpgsql SECURITY DEFINER SET search_path = fin, pg_temp AS $$
DECLARE
    e fin.entry;
    charge numeric;
BEGIN
    SELECT * INTO e FROM fin.entry WHERE id = p_reservation FOR UPDATE;
    IF NOT FOUND THEN
        RAISE EXCEPTION 'KF_FIN_NO_RESERVATION: %', p_reservation;
    END IF;
    IF e.status <> 'RESERVED' THEN
        RAISE EXCEPTION 'KF_FIN_CLOSED: reserva % já está %', p_reservation, e.status;
    END IF;
    charge := fin.worst_case(e);
    UPDATE fin.entry SET status = 'FAILED', charged_usd = charge, closed_at = clock_timestamp(),
           detail = left(p_detail, 500) WHERE id = e.id;
    RETURN charge;
END $$;

CREATE FUNCTION fin.status(p_envelope text)
RETURNS TABLE (cap_usd numeric, committed_usd numeric, available_usd numeric, settled_usd numeric,
               unsettled_reservations integer, unsettled_usd numeric, failed_usd numeric, requests integer,
               max_requests integer, tripped_reason text)
LANGUAGE sql STABLE SECURITY DEFINER SET search_path = fin, pg_temp AS $$
    SELECT e.cap_usd,
           fin.committed(e.id),
           e.cap_usd - fin.committed(e.id),
           COALESCE((SELECT SUM(charged_usd) FROM fin.entry WHERE envelope_id = e.id AND status = 'SETTLED'), 0),
           (SELECT count(*)::integer FROM fin.entry WHERE envelope_id = e.id AND status = 'RESERVED'),
           COALESCE((SELECT SUM(reserved_usd) FROM fin.entry WHERE envelope_id = e.id AND status = 'RESERVED'), 0),
           COALESCE((SELECT SUM(charged_usd) FROM fin.entry WHERE envelope_id = e.id AND status = 'FAILED'), 0),
           (SELECT count(*)::integer FROM fin.entry WHERE envelope_id = e.id),
           e.max_requests,
           e.tripped_reason
    FROM fin.envelope e WHERE e.id = p_envelope
$$;

-- Reconciliação (dono da base, não a aplicação): regista o valor facturado pelo fornecedor num período e compara com o
-- registo. As entradas do período ficam associadas à reconciliação; as reservas por liquidar são contadas à parte.
CREATE FUNCTION fin.reconcile(p_envelope text, p_from timestamptz, p_to timestamptz, p_billed numeric, p_source text,
                              p_tolerance numeric DEFAULT 0.01)
RETURNS TABLE (reconciliation_id uuid, ledger_usd numeric, billed_usd numeric, difference_usd numeric,
               adjustment_usd numeric, unsettled integer)
LANGUAGE plpgsql SET search_path = fin, pg_temp AS $$
DECLARE
    rid uuid := gen_random_uuid();
    env fin.envelope;
    ledger numeric;
    pending integer;
    adj numeric;
BEGIN
    SELECT * INTO env FROM fin.envelope WHERE id = p_envelope FOR UPDATE;
    IF NOT FOUND THEN
        RAISE EXCEPTION 'KF_FIN_NO_ENVELOPE: envelope % inexistente', p_envelope;
    END IF;
    IF p_to <= p_from THEN
        RAISE EXCEPTION 'KF_FIN_PERIOD: período vazio';
    END IF;
    -- Só períodos já fechados: uma reserva nova tem sempre reserved_at = clock_timestamp() > p_to.
    IF p_to > clock_timestamp() THEN
        RAISE EXCEPTION 'KF_FIN_OPEN_PERIOD: o período termina no futuro (%); reconciliar só períodos fechados', p_to;
    END IF;
    IF EXISTS (SELECT 1 FROM fin.reconciliation r WHERE r.envelope_id = p_envelope
               AND r.period_from < p_to AND p_from < r.period_to) THEN
        RAISE EXCEPTION 'KF_FIN_OVERLAP: período sobreposto a uma reconciliação anterior';
    END IF;
    SELECT count(*) INTO pending FROM fin.entry en
     WHERE en.envelope_id = p_envelope AND en.status = 'RESERVED' AND en.reserved_at >= p_from
       AND en.reserved_at < p_to;
    IF pending > 0 THEN
        RAISE EXCEPTION 'KF_FIN_UNSETTLED: % reservas por liquidar no período; liquidar ou dar como falhadas antes',
            pending;
    END IF;
    SELECT COALESCE(SUM(en.charged_usd), 0) INTO ledger FROM fin.entry en
     WHERE en.envelope_id = p_envelope AND en.reserved_at >= p_from AND en.reserved_at < p_to;
    adj := GREATEST(p_billed - ledger, 0);
    INSERT INTO fin.reconciliation (id, envelope_id, period_from, period_to, billed_usd, ledger_usd, unsettled,
                                    difference_usd, adjustment_usd, source)
    VALUES (rid, p_envelope, p_from, p_to, p_billed, ledger, 0, p_billed - ledger, adj, p_source);
    UPDATE fin.entry en SET reconciliation_id = rid
     WHERE en.envelope_id = p_envelope AND en.reserved_at >= p_from AND en.reserved_at < p_to;
    -- Facturado acima do registado (além da tolerância): o registo não é fiável; bloqueia até decisão.
    IF p_billed - ledger > p_tolerance AND env.tripped_reason IS NULL THEN
        UPDATE fin.envelope SET tripped_reason = format('facturação %s acima do registado %s (reconciliação %s)',
               p_billed, ledger, rid) WHERE id = p_envelope;
    END IF;
    RETURN QUERY SELECT rid, ledger, p_billed, p_billed - ledger, adj, 0;
END $$;

REVOKE ALL ON ALL TABLES IN SCHEMA fin FROM PUBLIC;
REVOKE ALL ON ALL FUNCTIONS IN SCHEMA fin FROM PUBLIC;

-- Papel da aplicação (criado antes deste script, sem atributos especiais): só as cinco operações controladas.
GRANT USAGE ON SCHEMA fin TO kf_fin_app;
GRANT EXECUTE ON FUNCTION fin.identity() TO kf_fin_app;
GRANT EXECUTE ON FUNCTION fin.reserve(text, text, text, integer, integer, text) TO kf_fin_app;
GRANT EXECUTE ON FUNCTION fin.settle(uuid, bigint, bigint, text) TO kf_fin_app;
GRANT EXECUTE ON FUNCTION fin.fail(uuid, text) TO kf_fin_app;
GRANT EXECUTE ON FUNCTION fin.status(text) TO kf_fin_app;
