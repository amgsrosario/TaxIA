package com.knowledgeflow.ai.grounding.scope;

import com.knowledgeflow.ai.grounding.scope.FiscalScope.FiscalOperation;
import com.knowledgeflow.ai.grounding.scope.FiscalScope.IncomeCategory;
import com.knowledgeflow.ai.grounding.scope.FiscalScope.TaxDomain;
import com.knowledgeflow.knowledge.enums.KnowledgeTopic;
import java.text.Normalizer;
import java.util.Collections;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import org.springframework.stereotype.Component;

/**
 * Classificador determinístico de âmbito fiscal (M4-SCOPE): dicionário versionado de expressões,
 * sem modelos, sem serviços externos.
 *
 * <p>O texto é normalizado (minúsculas, sem acentos, pontuação como espaço) e procurado por
 * palavra inteira. "Adicional ao IMI"/AIMI é detectado e retirado antes de procurar IMI. Uma
 * categoria de rendimentos implica o domínio IRS, salvo em contexto de IRC ou de IVA das rendas. O
 * dicionário cobre termos gerais da língua e do domínio fiscal; não deve receber termos feitos à
 * medida de perguntas concretas.
 */
@Component
public class FiscalScopeClassifier {

    /** Versão do dicionário — sobe sempre que as expressões mudam (rastreabilidade nos logs/testes). */
    public static final String DICTIONARY_VERSION = "2026-12-18.1";

    private static final Pattern AIMI =
            word("aimi|adicional (?:ao|do|de) (?:imi|imposto municipal sobre (?:os )?imoveis)");

    /** Objectos típicos de uma obrigação de conservação documental. */
    private static final String DOCUMENTS =
            "(?:documentos?|registos?|fa[c]?turas?|livros|comprovativos?|recibos?(?! verdes?)|papeis)";
    /** Verbo ou substantivo ("conservação dos documentos"); "conservatória" fica de fora. */
    private static final String KEEP_WORD = "(?:conserv(?!atori)|guard|arquiv)\\w*";
    /** Só formas verbais: depois do objecto, "conservação" é a do bem ("faturas das obras de conservação"). */
    private static final String KEEP_VERB = "(?:conserv|guard|arquiv)(?:ar|ad[oa]s?|e|em|o|ei|amos)";

    private static final Pattern MARKS = Pattern.compile("\\p{M}+");
    private static final Pattern NON_ALNUM = Pattern.compile("[^a-z0-9]+");

    /**
     * Formas expressas de exclusão de um imposto, imediatamente antes dele (KF-DEMO-PARCEIRO I1): "não é
     * IRC", "não estou sujeito a IRC", "não se trata de IRC", "sem ser IRC", "excluindo o IRC", "fora do
     * IRC", "excepto IRC", "IRS, não IRC". Lista fechada: "não pago IVA" ou "não tenho IRC" descrevem a
     * situação de quem pergunta dentro do imposto, não o excluem, e por isso não estão aqui.
     */
    private static final String EXCLUSION_LEAD = "(?:"
            + "nao (?:e|sao|seja|sejam|sendo|for|forem|sou|somos|estou|esta|estamos|estao)"
            + "(?: (?:sujeit\\w*|abrangid\\w*|enquadrad\\w*|tributad\\w*)(?: (?:a|ao|pelo|pela|em|no|na|de))?)?"
            + "|nao (?:se )?trata(?:ndo)?(?: se)? d[eoa]s?"
            + "|nao (?:esta|estao) em causa"
            + "|nao (?:se aplica|aplica se|e aplicavel|sao aplicaveis|interessa|interessam)"
            + "|nao (?:pergunto|estou a perguntar|quero saber|pretendo saber)(?: sobre| por| d[eoa])?"
            + "|sem ser|exclu\\w*|fora d[oa](?: ambito d[oa])?|excepto|exceto|salvo|nao)";
    private static final String ARTICLE = "(?: (?:o|a|os|as|do|da|de|em|no|na|ao|pelo|pela|sede de|em sede de))?";
    /** Impostos como palavras simples, depois de o AIMI ter sido reduzido a "aimi". */
    private static final Map<TaxDomain, String> DOMAIN_WORDS;
    /** Dúvida imediatamente antes da exclusão ("não sei se não é IRC", "será que não é IRC"). */
    /** Dúvida ou alternativa expressa: protege sempre ("Não sei se é IRS ou não é IRC"). */
    private static final Pattern DOUBT_BEFORE = Pattern.compile("\\b(?:se|sei|saber|duvida\\w*|talvez|sera|seria|ou)\\b");
    /** Palavra interrogativa: protege só sem contraste com outro imposto na mesma frase. */
    private static final Pattern QUESTION_WORD_BEFORE = Pattern.compile("\\b(?:qual|quais)\\b");
    /**
     * Pergunta sobre o próprio imposto ("Não é IRC?", "Porque não é IRC neste caso?", "Então não IRC?"):
     * numa oração interrogativa, a negação copulativa ou simples do imposto interroga, não exclui. "Quem
     * não é sujeito a IRC tem de…?" continua a ser exclusão.
     */
    private static final Pattern TAG_QUESTION = Pattern.compile(
            "nao (?:(?:e|sao|seja|sejam|sera|serao|era|eram)(?: (?:o|a|os|as|do|da|de|em|no|na))? \\w+$|(?:(?:o|a|ao|em|no|na) )?\\w+$)");
    /** Frases, com o sinal que as termina: o contraste e a interrogação avaliam-se dentro da mesma frase. */
    private static final Pattern SENTENCE = Pattern.compile("[^.;:!?\\n]+[.;:!?\\n]*");
    /** Orações, com o sinal que as termina. */
    private static final Pattern CLAUSE = Pattern.compile("[^.;:!?,\\n]+[.;:!?,\\n]*");

    private static final Map<TaxDomain, Pattern> DOMAINS;
    private static final Map<IncomeCategory, Pattern> CATEGORIES;
    private static final Map<FiscalOperation, Pattern> OPERATIONS;

    static {
        Map<TaxDomain, Pattern> domains = new LinkedHashMap<>();
        Map<IncomeCategory, Pattern> categories = new LinkedHashMap<>();
        Map<FiscalOperation, Pattern> operations = new LinkedHashMap<>();
        domains.put(TaxDomain.IMI, word("imi|imposto municipal sobre (?:os )?imoveis"));
        domains.put(TaxDomain.IMT, word("imt|imposto municipal sobre as transmissoes onerosas de imoveis"));
        domains.put(TaxDomain.IVA, word("iva|imposto sobre o valor acrescentado"));
        domains.put(TaxDomain.IRS, word("irs|imposto sobre o rendimento das pessoas singulares"));
        domains.put(TaxDomain.IRC, word("irc|imposto sobre o rendimento das pessoas colec?tivas"));

        // Categorias pelo tipo de rendimento, não pela pessoa ("reformado", "pensionista" descrevem
        // quem pergunta e não o rendimento em causa). "vencimento" fica de fora (também é "data de
        // vencimento"); "renda fixa/vitalícia" não são rendimentos prediais.
        categories.put(IncomeCategory.A, word(
                "categoria a(?! que)|salarios?|ordenados?|trabalho dependente|por conta de outrem"));
        categories.put(IncomeCategory.B, word(
                "categoria b(?! que)|trabalho independente|trabalhador(?:es)? independentes?|a[c]?tividade independente|recibos? verdes?"
                        + "|rendimentos empresariais|empresariais e profissionais"));
        categories.put(IncomeCategory.F, word(
                "categoria f(?! que)|rendas?(?! fixas?| vitalicias?)|arrend\\w*|prediais|inquilin\\w*|senhorio\\w*"));
        categories.put(IncomeCategory.G, word("categoria g(?! que)|mais valias?"));
        categories.put(IncomeCategory.H, word("categoria h(?! que)|pensao|pensoes"));

        operations.put(FiscalOperation.RETENCAO, word("retenc\\w*|reter|retid[oa]s?|retenha\\w*|retem"));
        operations.put(FiscalOperation.DEDUCAO, word("dedu\\w*|abat\\w*|despesas?|gastos?|encargos?"));
        // Conservação documental só com objecto documental (antes ou depois do verbo): "obras de
        // conservação" do imóvel e "guarda" de menores não são esta obrigação.
        operations.put(FiscalOperation.CONSERVACAO, word(
                KEEP_WORD + "(?: \\w+){0,3} " + DOCUMENTS + "|" + DOCUMENTS + "(?: \\w+){0,4} " + KEEP_VERB));
        operations.put(FiscalOperation.TRIBUTACAO_CONJUNTA,
                word("tributacao conjunta|tributad[oa]s? conjuntamente"));
        // "calculado em conjunto / conjuntamente" descreve a agregação da opção conjunta, não uma
        // pergunta sobre o cálculo do imposto. "calculado com base em…" continua a ser cálculo.
        operations.put(FiscalOperation.CALCULO, word(
                "calcul(?!ad[oa]s? (?:em conjunto|conjuntamente|juntos?|juntas?)\\b)\\w*"));
        operations.put(FiscalOperation.DECLARACAO, word(
                "declaracao periodica|declaracao anual|declaracao de rendimentos|modelo 3"
                        + "|entrega da declaracao|entregar a declaracao"));
        operations.put(FiscalOperation.EMISSAO, word("emit\\w*|emissao"));

        DOMAINS = Collections.unmodifiableMap(domains);
        Map<TaxDomain, String> domainWords = new LinkedHashMap<>();
        domainWords.put(TaxDomain.AIMI, "aimi");
        domainWords.put(TaxDomain.IMI, "imi|imposto municipal sobre (?:os )?imoveis");
        domainWords.put(TaxDomain.IMT, "imt|imposto municipal sobre as transmissoes onerosas de imoveis");
        domainWords.put(TaxDomain.IVA, "iva|imposto sobre o valor acrescentado");
        domainWords.put(TaxDomain.IRS, "irs|imposto sobre o rendimento das pessoas singulares");
        domainWords.put(TaxDomain.IRC, "irc|imposto sobre o rendimento das pessoas colec?tivas");
        DOMAIN_WORDS = Collections.unmodifiableMap(domainWords);
        CATEGORIES = Collections.unmodifiableMap(categories);
        OPERATIONS = Collections.unmodifiableMap(operations);
    }

    /** Âmbito de uma pergunta (ou de qualquer texto livre). */
    public FiscalScope classify(String text) {
        return classify(text, true);
    }

    /**
     * @param withExclusions {@code true} para a pergunta do utilizador (I1); {@code false} para as Q&amp;A
     *        candidatas, cujo âmbito fica exactamente como antes do I1
     */
    private FiscalScope classify(String text, boolean withExclusions) {
        String normalized = normalize(text);

        Set<TaxDomain> domains = EnumSet.noneOf(TaxDomain.class);
        String withoutAimi = normalized;
        if (AIMI.matcher(normalized).find()) {
            domains.add(TaxDomain.AIMI);
            withoutAimi = AIMI.matcher(normalized).replaceAll(" ");
        }
        for (Map.Entry<TaxDomain, Pattern> e : DOMAINS.entrySet()) {
            if (e.getValue().matcher(withoutAimi).find()) {
                domains.add(e.getKey());
            }
        }
        // I1: os impostos expressamente excluídos saem dos domínios antes da inferência de IRS pelas
        // categorias e do contexto de IRC (uma menção negada de IRC não é contexto de IRC).
        Set<TaxDomain> excluded = withExclusions ? excludedDomains(text) : EnumSet.noneOf(TaxDomain.class);
        domains.removeAll(excluded);

        Set<IncomeCategory> categories = EnumSet.noneOf(IncomeCategory.class);
        CATEGORIES.forEach((category, pattern) -> {
            if (pattern.matcher(normalized).find()) {
                categories.add(category);
            }
        });
        boolean otherIncomeTaxContext = domains.contains(TaxDomain.IRC)
                || (domains.contains(TaxDomain.IVA) && categories.equals(EnumSet.of(IncomeCategory.F)));
        if (!categories.isEmpty() && !otherIncomeTaxContext && !excluded.contains(TaxDomain.IRS)) {
            // Categorias de rendimentos são do IRS, também ao lado de impostos sobre o património
            // (o IMI de um prédio arrendado é gasto da categoria F) ou de uma menção ao IVA de quem
            // passa recibos verdes. Não se acrescenta IRS quando a pergunta nomeia IRC, nem para
            // "IVA das rendas": aí as rendas são matéria desse imposto e a verificação de domínio
            // tem de continuar a valer.
            domains.add(TaxDomain.IRS);
        }

        Set<FiscalOperation> operations = EnumSet.noneOf(FiscalOperation.class);
        OPERATIONS.forEach((operation, pattern) -> {
            if (pattern.matcher(normalized).find()) {
                operations.add(operation);
            }
        });
        return new FiscalScope(domains, categories, operations, excluded);
    }

    /**
     * Impostos expressamente excluídos (I1), oração a oração. Não contam: a dúvida nas três palavras
     * anteriores ("não sei se não é IRC"), a pergunta directa ("Não é IRC?") e as menções sem forma de
     * exclusão (comparação, referência). "não é IRS nem IRC" exclui os dois.
     */
    static Set<TaxDomain> excludedDomains(String text) {
        Set<TaxDomain> excluded = EnumSet.noneOf(TaxDomain.class);
        if (text == null || text.isBlank()) {
            return excluded;
        }
        java.util.regex.Matcher sentences = SENTENCE.matcher(text);
        while (sentences.find()) {
            // O carácter interrogativo é o da frase inteira ("Não é IRC, neste caso?"), não o da oração.
            String sentence = sentences.group();
            boolean interrogative = sentence.contains("?");
            String wholeSentence = AIMI.matcher(normalize(sentence)).replaceAll("aimi");
            java.util.regex.Matcher clauses = CLAUSE.matcher(sentence);
            StringBuilder earlierClauses = new StringBuilder();
            while (clauses.find()) {
                String raw = clauses.group();
                String clause = AIMI.matcher(normalize(raw)).replaceAll("aimi");
                String earlier = earlierClauses.toString();
                earlierClauses.append(' ').append(clause);
                for (Map.Entry<TaxDomain, String> e : DOMAIN_WORDS.entrySet()) {
                    java.util.regex.Matcher m = Pattern.compile("\\b" + EXCLUSION_LEAD + ARTICLE + " (?:" + e.getValue() + ")\\b")
                            .matcher(clause);
                    while (m.find()) {
                        String before = clause.substring(0, m.start()).trim();
                        // A janela de dúvida atravessa as vírgulas: as três palavras anteriores na frase.
                        String beforeInSentence = (earlier + " " + before).trim();
                        String[] tokens = beforeInSentence.isEmpty() ? new String[0] : beforeInSentence.split(" +");
                        String window = String.join(" ",
                                java.util.Arrays.copyOfRange(tokens, Math.max(0, tokens.length - 3), tokens.length));
                        // Precedência: (1) dúvida ou alternativa expressa protege sempre; (2) havendo outro
                        // imposto na mesma frase, em qualquer posição, a negação é contraste e prevalece a
                        // exclusão (efeito: resposta-limite); (3) sem contraste, palavra interrogativa e
                        // pergunta directa não são exclusão.
                        if (DOUBT_BEFORE.matcher(window).find()) continue;
                        boolean contrast = mentionsOtherDomain(wholeSentence, e.getKey());
                        if (!contrast && QUESTION_WORD_BEFORE.matcher(window).find()) continue;
                        // Pergunta directa ("Não é IRC?", "E não é IRC neste caso?", "Então não IRC?") não é
                        // exclusão, salvo se a mesma frase nomear outro imposto, antes ou depois: aí é
                        // contraste ("IRS e não IRC?", "Não IRC, apenas IRS, qual o prazo?"). Na dúvida
                        // prevalece a exclusão, cujo efeito é uma resposta-limite e não o uso de conhecimento
                        // do imposto excluído.
                        if (!contrast && interrogative && TAG_QUESTION.matcher(m.group()).lookingAt()) continue;
                        excluded.add(e.getKey());
                        chained(clause.substring(m.end()), excluded);
                    }
                }
            }
        }
        return excluded;
    }

    private static boolean mentionsOtherDomain(String normalizedText, TaxDomain self) {
        for (Map.Entry<TaxDomain, String> e : DOMAIN_WORDS.entrySet()) {
            if (e.getKey() != self && Pattern.compile("\\b(?:" + e.getValue() + ")\\b").matcher(normalizedText).find()) {
                return true;
            }
        }
        return false;
    }

    /** "… nem IRC", "… nem o IVA": a exclusão estende-se aos impostos encadeados por "nem". */
    private static void chained(String rest, Set<TaxDomain> excluded) {
        String remaining = rest;
        boolean found = true;
        while (found) {
            found = false;
            for (Map.Entry<TaxDomain, String> e : DOMAIN_WORDS.entrySet()) {
                java.util.regex.Matcher m = Pattern.compile("^ nem" + ARTICLE + " (?:" + e.getValue() + ")\\b").matcher(remaining);
                if (m.find()) {
                    excluded.add(e.getKey());
                    remaining = remaining.substring(m.end());
                    found = true;
                    break;
                }
            }
        }
    }

    /**
     * Âmbito de uma Q&amp;A candidata: o tema (quando designa um imposto) mais o subtema e a pergunta.
     * A resposta não é usada, para não importar termos de enquadramento como âmbito.
     */
    public FiscalScope classifyCandidate(KnowledgeTopic topic, String subtopic, String question) {
        // A exclusão (I1) é só da pergunta do utilizador: a candidata é classificada sem ela, com o
        // âmbito exactamente igual ao anterior (incluindo a inferência de IRS pelas categorias).
        FiscalScope fromText = classify(join(subtopic, question), false);
        Set<TaxDomain> domains = fromText.domains().isEmpty()
                ? EnumSet.noneOf(TaxDomain.class) : EnumSet.copyOf(fromText.domains());
        if (topic != null) {
            switch (topic) {
                case IRS -> domains.add(TaxDomain.IRS);
                case IVA -> domains.add(TaxDomain.IVA);
                case IRC -> domains.add(TaxDomain.IRC);
                default -> { } // PROCEDIMENTO_TRIBUTARIO, FATURACAO, … não determinam o imposto
            }
        }
        return new FiscalScope(domains, fromText.incomeCategories(), fromText.operations());
    }

    static String normalize(String text) {
        if (text == null) {
            return "";
        }
        String noAccents = MARKS.matcher(Normalizer.normalize(text, Normalizer.Form.NFD)).replaceAll("");
        return NON_ALNUM.matcher(noAccents.toLowerCase(Locale.ROOT)).replaceAll(" ").trim();
    }

    private static String join(String a, String b) {
        return (a == null ? "" : a) + " " + (b == null ? "" : b);
    }

    private static Pattern word(String alternatives) {
        return Pattern.compile("\\b(?:" + alternatives + ")\\b");
    }
}
