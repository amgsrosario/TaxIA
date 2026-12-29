-- KF-DEMO-01 — autoridade financeira L6 (base dedicada, separada da aplicação, do piloto e da autoridade R-4).
--
-- Corre como dono da base (papel kf_fin_owner), uma única vez, ao constituir a autoridade. A aplicação liga-se com o
-- papel kf_fin_app, que não tem privilégio sobre as tabelas: só executa as funções fin.reserve, fin.settle, fin.fail,
-- fin.status e fin.identity. O tecto, os limites e os preços ficam aqui, fora do alcance da aplicação.
--
-- Regras:
--   * reserva preventiva do custo máximo admissível de cada tentativa, antes do envio;
--   * bloqueio do envelope (SELECT ... FOR UPDATE) em cada reserva: pedidos concorrentes são serializados;
--   * comprometido = liquidadas (custo real) + reservas por liquidar (valor reservado) + falhadas (valor reservado);
--   * recusa antes de ultrapassar o tecto, o número de pedidos ou os limites de tokens;
--   * liquidação acima do reservado, ou modelo diferente do reservado, dispara o envelope (bloqueio até decisão);
--   * reconciliação com a facturação do fornecedor por período, com diferença registada.

CREATE SCHEMA IF NOT EXISTS fin;
REVOKE ALL ON SCHEMA fin FROM PUBLIC;

CREATE TABLE fin.envelope (
    id                 text PRIMARY KEY,
    cap_usd            numeric(12, 6) NOT NULL CHECK (cap_usd > 0),
    max_requests       integer        NOT NULL CHECK (max_requests > 0),
    max_input_tokens   integer        NOT NULL CHECK (max_input_tokens > 0),
    max_output_tokens  integer        NOT NULL CHECK (max_output_tokens > 0),
    tripped_reason     text,
    created_at         timestamptz    NOT NULL DEFAULT now()
);

CREATE TABLE fin.price (
    provider              text           NOT NULL,
    model                 text           NOT NULL,
    input_usd_per_mtok    numeric(12, 6) NOT NULL CHECK (input_usd_per_mtok > 0),
    output_usd_per_mtok   numeric(12, 6) NOT NULL CHECK (output_usd_per_mtok > 0),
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
    reserved_usd       numeric(12, 6) NOT NULL,
    status             text           NOT NULL CHECK (status IN ('RESERVED', 'SETTLED', 'FAILED')),
    input_tokens       bigint,
    output_tokens      bigint,
    model_reported     text,
    charged_usd        numeric(12, 6),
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
    billed_usd      numeric(12, 6) NOT NULL CHECK (billed_usd >= 0),
    ledger_usd      numeric(12, 6) NOT NULL,
    unsettled       integer        NOT NULL,
    difference_usd  numeric(12, 6) NOT NULL,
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
           AND NEW.created_at = OLD.created_at AND OLD.tripped_reason IS NULL AND NEW.tripped_reason IS NOT NULL THEN
            RETURN NEW;
        END IF;
    END IF;
    RAISE EXCEPTION 'KF_FIN_IMMUTABLE: % de fin.envelope não é permitido', TG_OP;
END $$;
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

-- Valor comprometido do envelope: tudo o que pode ter sido ou vir a ser facturado.
CREATE FUNCTION fin.committed(p_envelope text) RETURNS numeric LANGUAGE sql STABLE AS $$
    SELECT COALESCE(SUM(CASE WHEN status = 'RESERVED' THEN reserved_usd ELSE charged_usd END), 0)
    FROM fin.entry WHERE envelope_id = p_envelope
$$;

CREATE FUNCTION fin.cost(p_provider text, p_model text, p_in bigint, p_out bigint) RETURNS numeric
LANGUAGE plpgsql STABLE AS $$
DECLARE pr fin.price;
BEGIN
    SELECT * INTO pr FROM fin.price WHERE provider = p_provider AND model = p_model;
    IF NOT FOUND THEN
        RAISE EXCEPTION 'KF_FIN_UNKNOWN_MODEL: sem preço para %/%', p_provider, p_model;
    END IF;
    RETURN round((p_in * pr.input_usd_per_mtok + p_out * pr.output_usd_per_mtok) / 1000000, 6);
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
    amount := fin.cost(p_provider, p_model, p_max_input_tokens, p_max_output_tokens);
    total := fin.committed(p_envelope);
    IF total + amount > env.cap_usd THEN
        RAISE EXCEPTION 'KF_FIN_CAP: comprometido % + reserva % ultrapassaria o tecto %', total, amount, env.cap_usd;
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
        -- Sem contagem do fornecedor: fica cobrada pelo valor reservado.
        UPDATE fin.entry SET status = 'FAILED', charged_usd = e.reserved_usd, closed_at = clock_timestamp(),
               detail = 'liquidação sem contagem de tokens' WHERE id = e.id;
        RETURN e.reserved_usd;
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

CREATE FUNCTION fin.fail(p_reservation uuid, p_detail text) RETURNS numeric
LANGUAGE plpgsql SECURITY DEFINER SET search_path = fin, pg_temp AS $$
DECLARE e fin.entry;
BEGIN
    SELECT * INTO e FROM fin.entry WHERE id = p_reservation FOR UPDATE;
    IF NOT FOUND THEN
        RAISE EXCEPTION 'KF_FIN_NO_RESERVATION: %', p_reservation;
    END IF;
    IF e.status <> 'RESERVED' THEN
        RAISE EXCEPTION 'KF_FIN_CLOSED: reserva % já está %', p_reservation, e.status;
    END IF;
    -- Conservador: uma tentativa falhada pode ter sido facturada; fica cobrada pelo valor reservado até reconciliação.
    UPDATE fin.entry SET status = 'FAILED', charged_usd = e.reserved_usd, closed_at = clock_timestamp(),
           detail = left(p_detail, 500) WHERE id = e.id;
    RETURN e.reserved_usd;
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
CREATE FUNCTION fin.reconcile(p_envelope text, p_from timestamptz, p_to timestamptz, p_billed numeric, p_source text)
RETURNS TABLE (reconciliation_id uuid, ledger_usd numeric, billed_usd numeric, difference_usd numeric,
               unsettled integer)
LANGUAGE plpgsql SET search_path = fin, pg_temp AS $$
DECLARE
    rid uuid := gen_random_uuid();
    ledger numeric;
    pending integer;
BEGIN
    PERFORM 1 FROM fin.envelope WHERE id = p_envelope FOR UPDATE;
    SELECT COALESCE(SUM(charged_usd), 0) INTO ledger FROM fin.entry
     WHERE envelope_id = p_envelope AND status <> 'RESERVED' AND reserved_at >= p_from AND reserved_at < p_to;
    SELECT count(*) INTO pending FROM fin.entry
     WHERE envelope_id = p_envelope AND status = 'RESERVED' AND reserved_at >= p_from AND reserved_at < p_to;
    INSERT INTO fin.reconciliation (id, envelope_id, period_from, period_to, billed_usd, ledger_usd, unsettled,
                                    difference_usd, source)
    VALUES (rid, p_envelope, p_from, p_to, p_billed, ledger, pending, p_billed - ledger, p_source);
    UPDATE fin.entry en SET reconciliation_id = rid
     WHERE en.envelope_id = p_envelope AND en.status <> 'RESERVED' AND en.reserved_at >= p_from
       AND en.reserved_at < p_to AND en.reconciliation_id IS NULL;
    RETURN QUERY SELECT rid, ledger, p_billed, p_billed - ledger, pending;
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
