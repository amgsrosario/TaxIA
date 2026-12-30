-- KF-DEMO-01 — actualização 002 da autoridade constituída (dono da base): custos desconhecidos pelo pior caso absoluto.
-- Revisão final L6 (Codex), BLOCKER: uma falha fechada pelo valor estimado permitia acumular subavaliação.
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

CREATE OR REPLACE FUNCTION fin.fail(p_reservation uuid, p_detail text) RETURNS numeric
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


CREATE OR REPLACE FUNCTION fin.settle(p_reservation uuid, p_input_tokens bigint, p_output_tokens bigint, p_model_reported text)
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

REVOKE ALL ON FUNCTION fin.worst_case(fin.entry) FROM PUBLIC;
