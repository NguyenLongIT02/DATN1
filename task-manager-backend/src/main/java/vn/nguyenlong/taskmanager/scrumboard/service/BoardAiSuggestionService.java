package vn.nguyenlong.taskmanager.scrumboard.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.client.RestTemplate;
import vn.nguyenlong.taskmanager.core.auth.entity.User;
import vn.nguyenlong.taskmanager.core.exception.payload.NotFoundException;
import vn.nguyenlong.taskmanager.scrumboard.config.AiAssistantConfig;
import vn.nguyenlong.taskmanager.scrumboard.dto.request.AiBoardChatRequestDto;
import vn.nguyenlong.taskmanager.scrumboard.dto.response.AiBoardChatResponseDto;
import vn.nguyenlong.taskmanager.scrumboard.dto.response.AiBoardSuggestionDto;
import vn.nguyenlong.taskmanager.scrumboard.entity.BoardEntity;
import vn.nguyenlong.taskmanager.scrumboard.entity.BoardMemberEntity;
import vn.nguyenlong.taskmanager.scrumboard.entity.CardEntity;
import vn.nguyenlong.taskmanager.scrumboard.entity.CardMemberEntity;
import vn.nguyenlong.taskmanager.scrumboard.repository.BoardMemberRepository;
import vn.nguyenlong.taskmanager.scrumboard.repository.BoardRepository;
import vn.nguyenlong.taskmanager.scrumboard.repository.CardRepository;
import vn.nguyenlong.taskmanager.scrumboard.security.AuthzService;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

@Service
@Slf4j
@Transactional(readOnly = true)
public class BoardAiSuggestionService {

    private static final int MAX_ITEMS = 3;

    private final BoardRepository boardRepository;
    private final BoardMemberRepository boardMemberRepository;
    private final CardRepository cardRepository;
    private final AuthzService authzService;
    private final ObjectMapper objectMapper;
    private final AiAssistantConfig aiAssistantConfig;
    private final RestTemplate restTemplate;

    public BoardAiSuggestionService(
            BoardRepository boardRepository,
            BoardMemberRepository boardMemberRepository,
            CardRepository cardRepository,
            AuthzService authzService,
            ObjectMapper objectMapper,
            AiAssistantConfig aiAssistantConfig
    ) {
        this.boardRepository = boardRepository;
        this.boardMemberRepository = boardMemberRepository;
        this.cardRepository = cardRepository;
        this.authzService = authzService;
        this.objectMapper = objectMapper;
        this.aiAssistantConfig = aiAssistantConfig;

        SimpleClientHttpRequestFactory requestFactory = new SimpleClientHttpRequestFactory();
        requestFactory.setConnectTimeout(aiAssistantConfig.getTimeoutMs());
        requestFactory.setReadTimeout(aiAssistantConfig.getTimeoutMs());
        this.restTemplate = new RestTemplate(requestFactory);
    }

    public AiBoardSuggestionDto generateBoardSuggestions(Long boardId, Long currentUserId) {
        if (!authzService.isBoardMember(currentUserId, boardId)) {
            throw new AccessDeniedException("Chỉ thành viên board mới được dùng AI tư vấn");
        }

        BoardEntity board = boardRepository.findById(boardId)
                .orElseThrow(() -> new NotFoundException("Board not found with id: " + boardId));

        List<BoardMemberEntity> activeMembers = boardMemberRepository.findActiveByBoardId(boardId);
        List<CardEntity> cards = cardRepository.findByBoardIdWithMembers(boardId);

        Map<Long, Integer> workloadByUser = initializeWorkload(activeMembers, cards);
        List<CardInsight> insights = buildCardInsights(cards);

        List<AiBoardSuggestionDto.PriorityItem> priorities = buildPriorities(insights);
        List<AiBoardSuggestionDto.RiskItem> risks = buildRisks(insights);
        List<AiBoardSuggestionDto.AssignmentItem> assignments =
                buildAssignments(insights, activeMembers, workloadByUser);

        String ruleSummary = buildRuleSummary(board.getName(), cards.size(), priorities.size(), risks.size(), assignments.size());
        List<String> ruleActions = buildDefaultActions(priorities, risks, assignments);

        String summary = ruleSummary;
        List<String> nextActions = ruleActions;
        Set<String> groundedTerms = collectGroundedTerms(board.getName(), activeMembers, priorities, risks, assignments);

        boolean aiConfigured = aiAssistantConfig.hasApiKey();
        boolean aiUsed = false;
        String fallbackReason = null;

        if (aiAssistantConfig.isReady()) {
            try {
                AiNarrativeResult aiNarrative = requestAiNarrative(
                        board.getName(),
                        cards.size(),
                        activeMembers,
                        priorities,
                        risks,
                        assignments,
                        ruleSummary,
                        ruleActions
                );

                if (aiNarrative != null) {
                    GroundedNarrative groundedNarrative = applyGroundedNarrative(
                            aiNarrative,
                            ruleSummary,
                            ruleActions,
                            groundedTerms
                    );

                    summary = groundedNarrative.getSummary();
                    nextActions = groundedNarrative.getNextActions();
                    aiUsed = groundedNarrative.isAiContributionAccepted();

                    if (!groundedNarrative.isAiContributionAccepted()) {
                        fallbackReason = "Phản hồi AI không bám dữ liệu thật của board, hệ thống chuyển sang gợi ý theo rule.";
                    } else if (groundedNarrative.isPartiallyAccepted()) {
                        fallbackReason = "Phản hồi AI có chi tiết chưa xác minh; hệ thống chỉ giữ phần bám dữ liệu.";
                    }
                } else {
                    fallbackReason = "AI không trả nội dung, hệ thống chuyển sang gợi ý theo rule.";
                }
            } catch (Exception ex) {
                log.warn("AI suggestion call failed for board {}: {}", boardId, ex.getMessage());
                fallbackReason = "Gọi AI thất bại, hệ thống chuyển sang gợi ý theo rule.";
            }
        } else if (!aiAssistantConfig.isEnabled()) {
            fallbackReason = "AI assistant đang bị tắt trong cấu hình.";
        } else if (!aiConfigured) {
            fallbackReason = "Thiếu AI API key. Hãy cấu hình GROQ_API_KEY (hoặc AI_API_KEY) để bật AI tư vấn.";
        }

        return AiBoardSuggestionDto.builder()
                .boardName(board.getName())
                .aiConfigured(aiConfigured)
                .aiUsed(aiUsed)
                .provider(aiAssistantConfig.getProvider())
                .model(aiAssistantConfig.getModel())
                .generatedAt(Instant.now().toString())
                .summary(summary)
                .nextActions(nextActions)
                .fallbackReason(fallbackReason)
                .priorities(priorities)
                .risks(risks)
                .assignments(assignments)
                .build();
    }

    public AiBoardChatResponseDto answerBoardQuestion(
            Long boardId,
            Long currentUserId,
            AiBoardChatRequestDto request
    ) {
        if (!authzService.isBoardMember(currentUserId, boardId)) {
            throw new AccessDeniedException("Chỉ thành viên board mới được chat với AI");
        }

        BoardEntity board = boardRepository.findById(boardId)
                .orElseThrow(() -> new NotFoundException("Board not found with id: " + boardId));

        List<BoardMemberEntity> activeMembers = boardMemberRepository.findActiveByBoardId(boardId);
        List<CardEntity> cards = cardRepository.findByBoardIdWithMembers(boardId);

        Map<Long, Integer> workloadByUser = initializeWorkload(activeMembers, cards);
        List<CardInsight> insights = buildCardInsights(cards);

        List<AiBoardSuggestionDto.PriorityItem> priorities = buildPriorities(insights);
        List<AiBoardSuggestionDto.RiskItem> risks = buildRisks(insights);
        List<AiBoardSuggestionDto.AssignmentItem> assignments =
                buildAssignments(insights, activeMembers, workloadByUser);

        String ruleSummary = buildRuleSummary(board.getName(), cards.size(), priorities.size(), risks.size(), assignments.size());
        List<String> ruleActions = buildDefaultActions(priorities, risks, assignments);

        String question = request != null && request.getQuestion() != null
                ? request.getQuestion().trim()
                : "";

        Set<String> groundedTerms = collectGroundedTermsForChat(
                board.getName(),
                activeMembers,
                cards,
                priorities,
                risks,
                assignments
        );

        FallbackChatResult fallbackChatResult = buildFallbackChatAnswer(
                question,
                board.getName(),
                cards.size(),
                priorities,
                risks,
                assignments
        );

        String answer = fallbackChatResult.getAnswer();
        List<Long> referencedCardIds = fallbackChatResult.getReferencedCardIds();
        List<Long> referencedUserIds = fallbackChatResult.getReferencedUserIds();
        List<String> referencedListNames = fallbackChatResult.getReferencedListNames();

        boolean aiConfigured = aiAssistantConfig.hasApiKey();
        boolean aiUsed = false;
        String fallbackReason = null;

        if (aiAssistantConfig.isReady()) {
            try {
                AiChatResult aiChatResult = requestAiChatAnswer(
                        board.getName(),
                        question,
                        request != null ? request.getHistory() : null,
                        activeMembers,
                        cards,
                        priorities,
                        risks,
                        assignments,
                        ruleSummary,
                        ruleActions
                );

                if (aiChatResult != null) {
                    GroundedChatResult groundedChatResult = applyGroundedChatResult(
                            aiChatResult,
                            groundedTerms,
                            activeMembers,
                            cards
                    );

                    if (groundedChatResult.isAccepted()) {
                        answer = groundedChatResult.getAnswer();
                        referencedCardIds = groundedChatResult.getReferencedCardIds();
                        referencedUserIds = groundedChatResult.getReferencedUserIds();
                        referencedListNames = groundedChatResult.getReferencedListNames();
                        aiUsed = true;

                        if (groundedChatResult.isPartiallyAccepted()) {
                            fallbackReason = "Phản hồi chat AI có tham chiếu chưa xác minh; hệ thống chỉ giữ tham chiếu bám dữ liệu.";
                        }
                    } else {
                        fallbackReason = "Phản hồi chat AI không bám dữ liệu thật của board, hệ thống chuyển sang câu trả lời theo rule.";
                    }
                } else {
                    fallbackReason = "AI không trả nội dung chat, hệ thống chuyển sang câu trả lời theo rule.";
                }
            } catch (Exception ex) {
                log.warn("AI chat call failed for board {}: {}", boardId, ex.getMessage());
                fallbackReason = "Gọi AI chat thất bại, hệ thống chuyển sang câu trả lời theo rule.";
            }
        } else if (!aiAssistantConfig.isEnabled()) {
            fallbackReason = "AI assistant đang bị tắt trong cấu hình.";
        } else if (!aiConfigured) {
            fallbackReason = "Thiếu AI API key. Hãy cấu hình GROQ_API_KEY (hoặc AI_API_KEY) để bật AI chat.";
        }

        return AiBoardChatResponseDto.builder()
                .boardName(board.getName())
                .aiConfigured(aiConfigured)
                .aiUsed(aiUsed)
                .provider(aiAssistantConfig.getProvider())
                .model(aiAssistantConfig.getModel())
                .generatedAt(Instant.now().toString())
                .answer(answer)
                .fallbackReason(fallbackReason)
                .referencedCardIds(referencedCardIds)
                .referencedUserIds(referencedUserIds)
                .referencedListNames(referencedListNames)
                .build();
    }

    private Map<Long, Integer> initializeWorkload(List<BoardMemberEntity> members, List<CardEntity> cards) {
        Map<Long, Integer> workload = new LinkedHashMap<>();

        for (BoardMemberEntity member : members) {
            User user = member.getUser();
            if (user != null && user.getId() != null) {
                workload.put(user.getId(), 0);
            }
        }

        for (CardEntity card : cards) {
            if (card.getMembers() == null) {
                continue;
            }

            for (CardMemberEntity cardMember : card.getMembers()) {
                if (cardMember.getUser() == null || cardMember.getUser().getId() == null) {
                    continue;
                }

                Long userId = cardMember.getUser().getId();
                Integer current = workload.containsKey(userId) ? workload.get(userId) : 0;
                workload.put(userId, current + 1);
            }
        }

        return workload;
    }

    private List<CardInsight> buildCardInsights(List<CardEntity> cards) {
        List<CardInsight> insights = new ArrayList<>();

        for (CardEntity card : cards) {
            insights.add(evaluateCard(card));
        }

        return insights;
    }

    private CardInsight evaluateCard(CardEntity card) {
        Instant now = Instant.now();
        String listName = card.getList() != null ? card.getList().getName() : "Unknown";
        boolean doneCard = isDoneListName(listName);
        int assigneeCount = card.getMembers() == null ? 0 : card.getMembers().size();
        boolean noAssignee = assigneeCount == 0;

        int priorityScore = 0;
        int riskScore = 0;
        List<String> reasons = new ArrayList<>();

        Instant dueDate = card.getDate();
        if (!doneCard && dueDate != null) {
            if (dueDate.isBefore(now)) {
                priorityScore += 3;
                riskScore += 3;
                reasons.add("Quá hạn");
            } else if (dueDate.isBefore(now.plus(24, ChronoUnit.HOURS))) {
                priorityScore += 3;
                riskScore += 2;
                reasons.add("Đến hạn trong 24 giờ");
            }
        }

        if (!doneCard && noAssignee) {
            priorityScore += 2;
            riskScore += 2;
            reasons.add("Chưa có người phụ trách");
        }

        Instant updatedAt = card.getUpdatedAt();
        if (!doneCard && updatedAt != null && updatedAt.isBefore(now.minus(72, ChronoUnit.HOURS))) {
            priorityScore += 1;
            riskScore += 2;
            reasons.add("Không cập nhật hơn 3 ngày");
        }

        if (doneCard) {
            priorityScore = Math.max(0, priorityScore - 2);
            riskScore = Math.max(0, riskScore - 1);
        }

        if (reasons.isEmpty()) {
            reasons.add(doneCard ? "Đã ở danh sách hoàn thành" : "Chưa có tín hiệu rủi ro mạnh");
        }

        return new CardInsight(card, listName, priorityScore, riskScore, reasons, noAssignee, assigneeCount, dueDate, doneCard);
    }

    private List<AiBoardSuggestionDto.PriorityItem> buildPriorities(List<CardInsight> insights) {
        List<CardInsight> candidates = new ArrayList<>();
        for (CardInsight insight : insights) {
            if (!insight.isDoneCard() && insight.getPriorityScore() > 0) {
                candidates.add(insight);
            }
        }

        Collections.sort(candidates, new Comparator<CardInsight>() {
            @Override
            public int compare(CardInsight a, CardInsight b) {
                int byPriority = Integer.compare(b.getPriorityScore(), a.getPriorityScore());
                if (byPriority != 0) {
                    return byPriority;
                }
                return Integer.compare(b.getRiskScore(), a.getRiskScore());
            }
        });

        List<AiBoardSuggestionDto.PriorityItem> result = new ArrayList<>();
        for (CardInsight insight : candidates) {
            if (result.size() >= MAX_ITEMS) {
                break;
            }

            result.add(AiBoardSuggestionDto.PriorityItem.builder()
                    .cardId(insight.getCard().getId())
                    .cardTitle(insight.getCard().getTitle())
                    .listName(insight.getListName())
                    .score(insight.getPriorityScore())
                    .reason(joinReasons(insight.getReasons()))
                    .dueDate(insight.getDueDate() != null ? insight.getDueDate().toString() : null)
                    .assigneeCount(insight.getAssigneeCount())
                    .build());
        }

        return result;
    }

    private List<AiBoardSuggestionDto.RiskItem> buildRisks(List<CardInsight> insights) {
        List<CardInsight> candidates = new ArrayList<>();
        for (CardInsight insight : insights) {
            if (!insight.isDoneCard() && insight.getRiskScore() > 0) {
                candidates.add(insight);
            }
        }

        Collections.sort(candidates, new Comparator<CardInsight>() {
            @Override
            public int compare(CardInsight a, CardInsight b) {
                int byRisk = Integer.compare(b.getRiskScore(), a.getRiskScore());
                if (byRisk != 0) {
                    return byRisk;
                }
                return Integer.compare(b.getPriorityScore(), a.getPriorityScore());
            }
        });

        List<AiBoardSuggestionDto.RiskItem> result = new ArrayList<>();
        for (CardInsight insight : candidates) {
            if (result.size() >= MAX_ITEMS) {
                break;
            }

            result.add(AiBoardSuggestionDto.RiskItem.builder()
                    .cardId(insight.getCard().getId())
                    .cardTitle(insight.getCard().getTitle())
                    .listName(insight.getListName())
                    .score(insight.getRiskScore())
                    .severity(toSeverity(insight.getRiskScore()))
                    .reason(joinReasons(insight.getReasons()))
                    .build());
        }

        return result;
    }

    private List<AiBoardSuggestionDto.AssignmentItem> buildAssignments(
            List<CardInsight> insights,
            List<BoardMemberEntity> activeMembers,
            Map<Long, Integer> workloadByUser
    ) {
        if (activeMembers == null || activeMembers.isEmpty()) {
            return Collections.emptyList();
        }

        List<CardInsight> candidates = new ArrayList<>();
        for (CardInsight insight : insights) {
            if (!insight.isDoneCard() && insight.isNoAssignee()) {
                candidates.add(insight);
            }
        }

        Collections.sort(candidates, new Comparator<CardInsight>() {
            @Override
            public int compare(CardInsight a, CardInsight b) {
                int byPriority = Integer.compare(b.getPriorityScore(), a.getPriorityScore());
                if (byPriority != 0) {
                    return byPriority;
                }
                return Integer.compare(b.getRiskScore(), a.getRiskScore());
            }
        });

        Map<Long, Integer> predictedLoad = new LinkedHashMap<>(workloadByUser);
        List<AiBoardSuggestionDto.AssignmentItem> result = new ArrayList<>();

        for (CardInsight insight : candidates) {
            if (result.size() >= MAX_ITEMS) {
                break;
            }

            BoardMemberEntity suggestedMember = pickLeastLoadedMember(activeMembers, predictedLoad);
            if (suggestedMember == null || suggestedMember.getUser() == null || suggestedMember.getUser().getId() == null) {
                continue;
            }

            Long userId = suggestedMember.getUser().getId();
            int currentLoad = predictedLoad.containsKey(userId) ? predictedLoad.get(userId) : 0;

            String displayName = suggestedMember.getUser().getFullName();
            if (displayName == null || displayName.trim().isEmpty()) {
                displayName = suggestedMember.getUser().getUsername();
            }

            String assignmentReason = "Chưa có người phụ trách";
            if (insight.getDueDate() != null && insight.getDueDate().isBefore(Instant.now().plus(24, ChronoUnit.HOURS))) {
                assignmentReason = assignmentReason + ", sắp đến hạn";
            }

            result.add(AiBoardSuggestionDto.AssignmentItem.builder()
                    .cardId(insight.getCard().getId())
                    .cardTitle(insight.getCard().getTitle())
                    .listName(insight.getListName())
                    .suggestedUserId(userId)
                    .suggestedUserName(displayName)
                    .currentLoad(currentLoad)
                    .reason(assignmentReason)
                    .build());

            predictedLoad.put(userId, currentLoad + 1);
        }

        return result;
    }

    private BoardMemberEntity pickLeastLoadedMember(List<BoardMemberEntity> members, Map<Long, Integer> workloadByUser) {
        BoardMemberEntity selected = null;
        int minLoad = Integer.MAX_VALUE;

        for (BoardMemberEntity member : members) {
            if (member.getUser() == null || member.getUser().getId() == null) {
                continue;
            }

            Long userId = member.getUser().getId();
            int load = workloadByUser.containsKey(userId) ? workloadByUser.get(userId) : 0;

            if (selected == null || load < minLoad) {
                selected = member;
                minLoad = load;
            }
        }

        return selected;
    }

    private String buildRuleSummary(
            String boardName,
            int totalCards,
            int priorityCount,
            int riskCount,
            int assignmentCount
    ) {
        if (totalCards == 0) {
            return "Board \"" + boardName + "\" chưa có thẻ nào. Hãy thêm thẻ để nhận tư vấn mạnh hơn.";
        }

        return String.format(
                Locale.ROOT,
                "Board \"%s\" hiện có %d thẻ. Mức ưu tiên: %d, tín hiệu rủi ro: %d, gợi ý phân công: %d.",
                boardName,
                totalCards,
                priorityCount,
                riskCount,
                assignmentCount
        );
    }

    private List<String> buildDefaultActions(
            List<AiBoardSuggestionDto.PriorityItem> priorities,
            List<AiBoardSuggestionDto.RiskItem> risks,
            List<AiBoardSuggestionDto.AssignmentItem> assignments
    ) {
        List<String> actions = new ArrayList<>();

        if (assignments != null && !assignments.isEmpty()) {
            AiBoardSuggestionDto.AssignmentItem a = assignments.get(0);
            actions.add("Phân công \"" + a.getCardTitle() + "\" cho " + a.getSuggestedUserName() + ".");
        }

        if (priorities != null && !priorities.isEmpty()) {
            AiBoardSuggestionDto.PriorityItem p = priorities.get(0);
            actions.add("Ưu tiên xử lý trước \"" + p.getCardTitle() + "\" trong list \"" + p.getListName() + "\".");
        }

        if (risks != null && !risks.isEmpty()) {
            AiBoardSuggestionDto.RiskItem r = risks.get(0);
            actions.add("Rà soát rủi ro ở thẻ \"" + r.getCardTitle() + "\" (" + r.getSeverity() + ").");
        }

        if (actions.isEmpty()) {
            actions.add("Chưa có việc khẩn cấp. Hãy duy trì cập nhật board thường xuyên.");
        }

        if (actions.size() > MAX_ITEMS) {
            return new ArrayList<>(actions.subList(0, MAX_ITEMS));
        }

        return actions;
    }

    private Set<String> collectGroundedTerms(
            String boardName,
            List<BoardMemberEntity> activeMembers,
            List<AiBoardSuggestionDto.PriorityItem> priorities,
            List<AiBoardSuggestionDto.RiskItem> risks,
            List<AiBoardSuggestionDto.AssignmentItem> assignments
    ) {
        Set<String> terms = new LinkedHashSet<>();

        addTerm(terms, boardName);

        if (activeMembers != null) {
            for (BoardMemberEntity member : activeMembers) {
                if (member == null || member.getUser() == null) {
                    continue;
                }
                addTerm(terms, member.getUser().getFullName());
                addTerm(terms, member.getUser().getUsername());
            }
        }

        if (priorities != null) {
            for (AiBoardSuggestionDto.PriorityItem priority : priorities) {
                if (priority == null) {
                    continue;
                }
                addTerm(terms, priority.getCardTitle());
                addTerm(terms, priority.getListName());
            }
        }

        if (risks != null) {
            for (AiBoardSuggestionDto.RiskItem risk : risks) {
                if (risk == null) {
                    continue;
                }
                addTerm(terms, risk.getCardTitle());
                addTerm(terms, risk.getListName());
            }
        }

        if (assignments != null) {
            for (AiBoardSuggestionDto.AssignmentItem assignment : assignments) {
                if (assignment == null) {
                    continue;
                }
                addTerm(terms, assignment.getCardTitle());
                addTerm(terms, assignment.getListName());
                addTerm(terms, assignment.getSuggestedUserName());
            }
        }

        return terms;
    }

    private GroundedNarrative applyGroundedNarrative(
            AiNarrativeResult aiNarrative,
            String fallbackSummary,
            List<String> fallbackActions,
            Set<String> groundedTerms
    ) {
        String summary = fallbackSummary;
        List<String> nextActions = new ArrayList<>(fallbackActions);
        boolean acceptedAny = false;
        boolean rejectedAny = false;

        String aiSummary = aiNarrative.getSummary();
        if (aiSummary != null && !aiSummary.trim().isEmpty()) {
            String trimmedSummary = aiSummary.trim();
            if (isGroundedSummary(trimmedSummary, fallbackSummary, groundedTerms)) {
                summary = trimmedSummary;
                acceptedAny = true;
            } else {
                rejectedAny = true;
            }
        }

        List<String> aiActions = aiNarrative.getNextActions();
        if (aiActions != null) {
            if (aiActions.size() > fallbackActions.size()) {
                rejectedAny = true;
            }

            int maxItems = Math.min(MAX_ITEMS, fallbackActions.size());
            for (int i = 0; i < maxItems; i++) {
                String fallbackAction = fallbackActions.get(i);
                String aiAction = i < aiActions.size() ? aiActions.get(i) : null;

                if (aiAction == null || aiAction.trim().isEmpty()) {
                    continue;
                }

                String trimmedAction = aiAction.trim();
                if (isGroundedAction(trimmedAction, fallbackAction, groundedTerms)) {
                    nextActions.set(i, trimmedAction);
                    acceptedAny = true;
                } else {
                    rejectedAny = true;
                }
            }
        }

        return new GroundedNarrative(summary, nextActions, acceptedAny, acceptedAny && rejectedAny);
    }

    private boolean isGroundedSummary(String candidate, String fallbackSummary, Set<String> groundedTerms) {
        if (candidate == null || candidate.trim().isEmpty()) {
            return false;
        }
        if (candidate.length() > 600) {
            return false;
        }
        // Allow AI to rephrase facts naturally; only enforce named-entity grounding, not exact number matching.
        if (!areQuotedTermsPreserved(candidate, fallbackSummary)) {
            return false;
        }
        return allQuotedTermsKnown(candidate, groundedTerms);
    }

    private boolean isGroundedAction(String candidate, String fallbackAction, Set<String> groundedTerms) {
        if (candidate == null || candidate.trim().isEmpty()) {
            return false;
        }
        if (candidate.length() > 220) {
            return false;
        }
        if (!areQuotedTermsPreserved(candidate, fallbackAction)) {
            return false;
        }
        if (!areReferencedTermsPreserved(candidate, fallbackAction, groundedTerms)) {
            return false;
        }
        return allQuotedTermsKnown(candidate, groundedTerms);
    }

    private boolean hasSameNumbers(String textA, String textB) {
        List<String> numbersA = extractNumbers(textA);
        List<String> numbersB = extractNumbers(textB);
        if (numbersA.size() != numbersB.size()) {
            return false;
        }

        for (int i = 0; i < numbersA.size(); i++) {
            if (!numbersA.get(i).equals(numbersB.get(i))) {
                return false;
            }
        }

        return true;
    }

    private List<String> extractNumbers(String text) {
        List<String> numbers = new ArrayList<>();
        if (text == null || text.isEmpty()) {
            return numbers;
        }

        StringBuilder current = new StringBuilder();
        for (int i = 0; i < text.length(); i++) {
            char ch = text.charAt(i);
            if (Character.isDigit(ch)) {
                current.append(ch);
            } else if (current.length() > 0) {
                numbers.add(current.toString());
                current.setLength(0);
            }
        }

        if (current.length() > 0) {
            numbers.add(current.toString());
        }

        return numbers;
    }

    private boolean areQuotedTermsPreserved(String candidate, String fallbackText) {
        List<String> requiredTerms = extractQuotedTerms(fallbackText);
        for (String required : requiredTerms) {
            if (!containsIgnoreCase(candidate, required)) {
                return false;
            }
        }
        return true;
    }

    private boolean areReferencedTermsPreserved(String candidate, String fallbackText, Set<String> groundedTerms) {
        if (groundedTerms == null || groundedTerms.isEmpty()) {
            return true;
        }

        for (String term : groundedTerms) {
            if (term == null || term.length() < 3) {
                continue;
            }

            if (containsIgnoreCase(fallbackText, term) && !containsIgnoreCase(candidate, term)) {
                return false;
            }
        }

        return true;
    }

    private boolean allQuotedTermsKnown(String text, Set<String> groundedTerms) {
        List<String> quotedTerms = extractQuotedTerms(text);
        for (String quoted : quotedTerms) {
            if (!termExistsIgnoreCase(groundedTerms, quoted)) {
                return false;
            }
        }
        return true;
    }

    private List<String> extractQuotedTerms(String text) {
        List<String> terms = new ArrayList<>();
        if (text == null || text.isEmpty()) {
            return terms;
        }

        int cursor = 0;
        while (cursor < text.length()) {
            int start = text.indexOf('"', cursor);
            if (start < 0) {
                break;
            }

            int end = text.indexOf('"', start + 1);
            if (end < 0) {
                break;
            }

            String candidate = text.substring(start + 1, end).trim();
            if (!candidate.isEmpty()) {
                terms.add(candidate);
            }
            cursor = end + 1;
        }

        return terms;
    }

    private boolean termExistsIgnoreCase(Set<String> terms, String value) {
        if (terms == null || terms.isEmpty() || value == null) {
            return false;
        }

        for (String term : terms) {
            if (term != null && term.equalsIgnoreCase(value)) {
                return true;
            }
        }

        return false;
    }

    private boolean containsIgnoreCase(String source, String target) {
        if (source == null || target == null) {
            return false;
        }
        return source.toLowerCase(Locale.ROOT).contains(target.toLowerCase(Locale.ROOT));
    }

    private void addTerm(Set<String> terms, String value) {
        if (terms == null || value == null) {
            return;
        }

        String normalized = value.trim();
        if (!normalized.isEmpty()) {
            terms.add(normalized);
        }
    }

    private Set<String> collectGroundedTermsForChat(
            String boardName,
            List<BoardMemberEntity> activeMembers,
            List<CardEntity> cards,
            List<AiBoardSuggestionDto.PriorityItem> priorities,
            List<AiBoardSuggestionDto.RiskItem> risks,
            List<AiBoardSuggestionDto.AssignmentItem> assignments
    ) {
        Set<String> terms = collectGroundedTerms(boardName, activeMembers, priorities, risks, assignments);

        if (cards != null) {
            for (CardEntity card : cards) {
                if (card == null) {
                    continue;
                }

                addTerm(terms, card.getTitle());
                addTerm(terms, card.getList() != null ? card.getList().getName() : null);
                if (card.getId() != null) {
                    addTerm(terms, String.valueOf(card.getId()));
                }
            }
        }

        return terms;
    }

    private FallbackChatResult buildFallbackChatAnswer(
            String question,
            String boardName,
            int totalCards,
            List<AiBoardSuggestionDto.PriorityItem> priorities,
            List<AiBoardSuggestionDto.RiskItem> risks,
            List<AiBoardSuggestionDto.AssignmentItem> assignments
    ) {
        String normalizedQuestion = question == null ? "" : question.trim().toLowerCase(Locale.ROOT);

        List<String> parts = new ArrayList<>();
        List<Long> referencedCardIds = new ArrayList<>();
        List<Long> referencedUserIds = new ArrayList<>();
        List<String> referencedListNames = new ArrayList<>();

        parts.add("Mình đang dựa hoàn toàn trên dữ liệu thật của board \"" + boardName + "\".");

        boolean handledByKeyword = false;

        if (containsAny(normalizedQuestion, "ưu tiên", "uu tien", "priority")) {
            handledByKeyword = true;
            if (priorities == null || priorities.isEmpty()) {
                parts.add("Hiện chưa có thẻ ưu tiên cao nổi bật.");
            } else {
                AiBoardSuggestionDto.PriorityItem top = priorities.get(0);
                String priorityReason = top.getReason() == null || top.getReason().isBlank()
                        ? "chưa có tín hiệu rủi ro mạnh"
                        : top.getReason();
                parts.add("Thẻ ưu tiên cao nhất hiện tại là \"" + top.getCardTitle() + "\" ở list \""
                        + top.getListName() + "\" với điểm " + top.getScore()
                        + ". Lý do ưu tiên: " + priorityReason + ".");
                addLongReference(referencedCardIds, top.getCardId());
                addStringReference(referencedListNames, top.getListName());
            }
        }

        if (containsAny(normalizedQuestion, "rủi ro", "rui ro", "risk")) {
            handledByKeyword = true;
            if (risks == null || risks.isEmpty()) {
                parts.add("Hiện chưa phát hiện rủi ro đáng chú ý.");
            } else {
                AiBoardSuggestionDto.RiskItem top = risks.get(0);
                String riskReason = top.getReason() == null || top.getReason().isBlank()
                        ? "chưa có mô tả chi tiết"
                        : top.getReason();
                parts.add("Rủi ro cần chú ý nhất là thẻ \"" + top.getCardTitle() + "\" ở list \""
                        + top.getListName() + "\" với mức " + top.getSeverity()
                        + ". Lý do: " + riskReason + ".");
                addLongReference(referencedCardIds, top.getCardId());
                addStringReference(referencedListNames, top.getListName());
            }
        }

        if (containsAny(normalizedQuestion, "phân công", "phan cong", "assign")) {
            handledByKeyword = true;
            if (assignments == null || assignments.isEmpty()) {
                parts.add("Hiện chưa có đề xuất phân công mới.");
            } else {
                AiBoardSuggestionDto.AssignmentItem top = assignments.get(0);
                String assignmentReason = top.getReason() == null || top.getReason().isBlank()
                        ? "khối lượng công việc hiện tại phù hợp"
                        : top.getReason();
                parts.add("Gợi ý phân công đầu tiên là giao \"" + top.getCardTitle() + "\" cho "
                        + top.getSuggestedUserName() + ". Lý do: " + assignmentReason + ".");
                addLongReference(referencedCardIds, top.getCardId());
                addLongReference(referencedUserIds, top.getSuggestedUserId());
                addStringReference(referencedListNames, top.getListName());
            }
        }

        if (!handledByKeyword) {
            parts.add("Hiện board có " + totalCards + " thẻ.");

            if (priorities != null && !priorities.isEmpty()) {
                AiBoardSuggestionDto.PriorityItem topPriority = priorities.get(0);
                parts.add("Ưu tiên hiện tại: \"" + topPriority.getCardTitle() + "\".");
                addLongReference(referencedCardIds, topPriority.getCardId());
                addStringReference(referencedListNames, topPriority.getListName());
            }

            if (assignments != null && !assignments.isEmpty()) {
                AiBoardSuggestionDto.AssignmentItem topAssignment = assignments.get(0);
                parts.add("Phân công gợi ý: \"" + topAssignment.getCardTitle() + "\" cho "
                        + topAssignment.getSuggestedUserName() + ".");
                addLongReference(referencedCardIds, topAssignment.getCardId());
                addLongReference(referencedUserIds, topAssignment.getSuggestedUserId());
                addStringReference(referencedListNames, topAssignment.getListName());
            }
        }

        return new FallbackChatResult(
                String.join(" ", parts),
                referencedCardIds,
                referencedUserIds,
                referencedListNames
        );
    }

    private boolean containsAny(String text, String... keywords) {
        if (text == null || keywords == null || keywords.length == 0) {
            return false;
        }

        for (String keyword : keywords) {
            if (keyword != null && !keyword.isBlank() && text.contains(keyword.toLowerCase(Locale.ROOT))) {
                return true;
            }
        }

        return false;
    }

    private void addLongReference(List<Long> values, Long value) {
        if (values == null || value == null) {
            return;
        }
        if (!values.contains(value)) {
            values.add(value);
        }
    }

    private void addStringReference(List<String> values, String value) {
        if (values == null || value == null || value.isBlank()) {
            return;
        }

        for (String existing : values) {
            if (existing != null && existing.equalsIgnoreCase(value)) {
                return;
            }
        }

        values.add(value);
    }

    private GroundedChatResult applyGroundedChatResult(
            AiChatResult aiChatResult,
            Set<String> groundedTerms,
            List<BoardMemberEntity> activeMembers,
            List<CardEntity> cards
    ) {
        if (aiChatResult == null || aiChatResult.getAnswer() == null) {
            return new GroundedChatResult(false, false, null, Collections.emptyList(), Collections.emptyList(), Collections.emptyList());
        }

        String trimmedAnswer = aiChatResult.getAnswer().trim();
        if (trimmedAnswer.isEmpty() || trimmedAnswer.length() > 2000) {
            return new GroundedChatResult(false, false, null, Collections.emptyList(), Collections.emptyList(), Collections.emptyList());
        }

        if (!allQuotedTermsKnown(trimmedAnswer, groundedTerms)) {
            return new GroundedChatResult(false, false, null, Collections.emptyList(), Collections.emptyList(), Collections.emptyList());
        }

        Set<Long> validCardIds = new LinkedHashSet<>();
        Set<Long> validUserIds = new LinkedHashSet<>();
        Map<String, String> validListNameMap = new LinkedHashMap<>();

        if (cards != null) {
            for (CardEntity card : cards) {
                if (card == null) {
                    continue;
                }

                if (card.getId() != null) {
                    validCardIds.add(card.getId());
                }

                if (card.getList() != null && card.getList().getName() != null) {
                    String rawListName = card.getList().getName().trim();
                    if (!rawListName.isEmpty()) {
                        validListNameMap.put(rawListName.toLowerCase(Locale.ROOT), rawListName);
                    }
                }
            }
        }

        if (activeMembers != null) {
            for (BoardMemberEntity member : activeMembers) {
                if (member == null || member.getUser() == null || member.getUser().getId() == null) {
                    continue;
                }
                validUserIds.add(member.getUser().getId());
            }
        }

        boolean droppedReference = false;

        List<Long> acceptedCardIds = new ArrayList<>();
        if (aiChatResult.getReferencedCardIds() != null) {
            for (Long cardId : aiChatResult.getReferencedCardIds()) {
                if (cardId == null) {
                    continue;
                }
                if (validCardIds.contains(cardId)) {
                    addLongReference(acceptedCardIds, cardId);
                } else {
                    droppedReference = true;
                }
            }
        }

        List<Long> acceptedUserIds = new ArrayList<>();
        if (aiChatResult.getReferencedUserIds() != null) {
            for (Long userId : aiChatResult.getReferencedUserIds()) {
                if (userId == null) {
                    continue;
                }
                if (validUserIds.contains(userId)) {
                    addLongReference(acceptedUserIds, userId);
                } else {
                    droppedReference = true;
                }
            }
        }

        List<String> acceptedListNames = new ArrayList<>();
        if (aiChatResult.getReferencedListNames() != null) {
            for (String listName : aiChatResult.getReferencedListNames()) {
                if (listName == null || listName.isBlank()) {
                    continue;
                }

                String canonical = findCanonicalListName(listName, validListNameMap);
                if (canonical != null) {
                    addStringReference(acceptedListNames, canonical);
                } else {
                    droppedReference = true;
                }
            }
        }

        if (droppedReference
                && acceptedCardIds.isEmpty()
                && acceptedUserIds.isEmpty()
                && acceptedListNames.isEmpty()) {
            return new GroundedChatResult(false, false, null, Collections.emptyList(), Collections.emptyList(), Collections.emptyList());
        }

        return new GroundedChatResult(
                true,
                droppedReference,
                trimmedAnswer,
                acceptedCardIds,
                acceptedUserIds,
                acceptedListNames
        );
    }

    private String findCanonicalListName(String rawListName, Map<String, String> validListNameMap) {
        if (rawListName == null || validListNameMap == null || validListNameMap.isEmpty()) {
            return null;
        }

        String normalized = rawListName.trim().toLowerCase(Locale.ROOT);
        return validListNameMap.get(normalized);
    }

    private AiChatResult requestAiChatAnswer(
            String boardName,
            String question,
            List<AiBoardChatRequestDto.ChatMessage> history,
            List<BoardMemberEntity> members,
            List<CardEntity> cards,
            List<AiBoardSuggestionDto.PriorityItem> priorities,
            List<AiBoardSuggestionDto.RiskItem> risks,
            List<AiBoardSuggestionDto.AssignmentItem> assignments,
            String fallbackSummary,
            List<String> fallbackActions
    ) throws Exception {
        String systemPrompt = "You are an experienced agile project manager and board assistant. "
                + "Answer in Vietnamese by default unless the user explicitly asks for another language. "
                + "You must base every statement on the provided board data — never invent cards, users, lists, due dates, workloads, or statuses that do not exist in the context. "
                + "When answering, reason like a senior PM: explain WHY something is a priority or risk, suggest concrete next steps, and highlight patterns you see (e.g. many overdue cards, unbalanced workload). "
                + "Be conversational, clear, and constructive. Use bullet-point style within the answer string when listing multiple items. "
                + "If the user asks something not covered by the data, say clearly what information is missing and suggest what they should update on the board. "
                + "Return ONLY valid JSON with exactly two keys: \"answer\" (a string) and \"references\" (an object). "
                + "The references object must contain exactly three keys: \"cardIds\" (array of numbers), \"userIds\" (array of numbers), \"listNames\" (array of strings). "
                + "Do not wrap the JSON in markdown code fences. Output raw JSON only.";

        Map<String, Object> promptData = new LinkedHashMap<>();
        promptData.put("boardName", boardName);
        promptData.put("members", buildMemberSnapshot(members));
        promptData.put("cards", buildCardSnapshot(cards));
        promptData.put("priorities", priorities);
        promptData.put("risks", risks);
        promptData.put("assignments", assignments);
        promptData.put("fallbackSummary", fallbackSummary);
        promptData.put("fallbackActions", fallbackActions);

        String contextPrompt = "Board context (JSON, read-only): " + objectMapper.writeValueAsString(promptData);

        Map<String, Object> requestBody = new LinkedHashMap<>();
        requestBody.put("model", aiAssistantConfig.getModel());
        requestBody.put("temperature", aiAssistantConfig.getTemperature());
        requestBody.put("max_tokens", aiAssistantConfig.getMaxTokens());

        List<Map<String, String>> messages = new ArrayList<>();

        Map<String, String> systemMessage = new LinkedHashMap<>();
        systemMessage.put("role", "system");
        systemMessage.put("content", systemPrompt);
        messages.add(systemMessage);

        Map<String, String> contextMessage = new LinkedHashMap<>();
        contextMessage.put("role", "user");
        contextMessage.put("content", contextPrompt);
        messages.add(contextMessage);

        if (history != null && !history.isEmpty()) {
            int start = Math.max(0, history.size() - 8);
            for (int i = start; i < history.size(); i++) {
                AiBoardChatRequestDto.ChatMessage chatMessage = history.get(i);
                if (chatMessage == null || chatMessage.getContent() == null || chatMessage.getContent().isBlank()) {
                    continue;
                }

                Map<String, String> historyMessage = new LinkedHashMap<>();
                historyMessage.put("role", normalizeChatRole(chatMessage.getRole()));
                historyMessage.put("content", chatMessage.getContent().trim());
                messages.add(historyMessage);
            }
        }

        Map<String, String> questionMessage = new LinkedHashMap<>();
        questionMessage.put("role", "user");
        questionMessage.put("content", "Current question: " + question);
        messages.add(questionMessage);

        requestBody.put("messages", messages);

        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.setBearerAuth(aiAssistantConfig.getApiKey());

        HttpEntity<Map<String, Object>> entity = new HttpEntity<>(requestBody, headers);
        ResponseEntity<JsonNode> response = restTemplate.exchange(
                aiAssistantConfig.getChatCompletionsUrl(),
                HttpMethod.POST,
                entity,
                JsonNode.class
        );

        JsonNode body = response.getBody();
        if (body == null) {
            return null;
        }

        JsonNode contentNode = body.path("choices").path(0).path("message").path("content");
        if (contentNode.isMissingNode() || contentNode.isNull()) {
            return null;
        }

        String content = contentNode.isTextual() ? contentNode.asText() : contentNode.toString();
        if (content == null || content.trim().isEmpty()) {
            return null;
        }

        JsonNode aiJson = parseAiJsonContent(content);
        if (aiJson == null) {
            return null;
        }

        String answer = safeText(aiJson.path("answer"));
        if (answer == null || answer.trim().isEmpty()) {
            return null;
        }

        JsonNode referencesNode = aiJson.path("references");
        List<Long> referencedCardIds = readLongList(referencesNode.path("cardIds"));
        List<Long> referencedUserIds = readLongList(referencesNode.path("userIds"));
        List<String> referencedListNames = readStringList(referencesNode.path("listNames"));

        return new AiChatResult(answer.trim(), referencedCardIds, referencedUserIds, referencedListNames);
    }

    private List<Map<String, Object>> buildMemberSnapshot(List<BoardMemberEntity> members) {
        List<Map<String, Object>> snapshot = new ArrayList<>();

        if (members == null) {
            return snapshot;
        }

        for (BoardMemberEntity member : members) {
            if (member == null || member.getUser() == null || member.getUser().getId() == null) {
                continue;
            }

            Map<String, Object> memberData = new LinkedHashMap<>();
            memberData.put("id", member.getUser().getId());
            memberData.put("fullName", member.getUser().getFullName());
            memberData.put("username", member.getUser().getUsername());
            snapshot.add(memberData);
        }

        return snapshot;
    }

    private List<Map<String, Object>> buildCardSnapshot(List<CardEntity> cards) {
        List<Map<String, Object>> snapshot = new ArrayList<>();

        if (cards == null) {
            return snapshot;
        }

        for (CardEntity card : cards) {
            if (card == null || card.getId() == null) {
                continue;
            }

            Map<String, Object> cardData = new LinkedHashMap<>();
            cardData.put("id", card.getId());
            cardData.put("title", card.getTitle());
            cardData.put("listName", card.getList() != null ? card.getList().getName() : null);
            cardData.put("dueDate", card.getDate() != null ? card.getDate().toString() : null);

            List<Long> assigneeIds = new ArrayList<>();
            List<String> assigneeNames = new ArrayList<>();

            if (card.getMembers() != null) {
                for (CardMemberEntity cardMember : card.getMembers()) {
                    if (cardMember == null || cardMember.getUser() == null || cardMember.getUser().getId() == null) {
                        continue;
                    }

                    addLongReference(assigneeIds, cardMember.getUser().getId());

                    String displayName = cardMember.getUser().getFullName();
                    if (displayName == null || displayName.isBlank()) {
                        displayName = cardMember.getUser().getUsername();
                    }
                    addStringReference(assigneeNames, displayName);
                }
            }

            cardData.put("assigneeIds", assigneeIds);
            cardData.put("assigneeNames", assigneeNames);
            snapshot.add(cardData);
        }

        return snapshot;
    }

    private String normalizeChatRole(String role) {
        if (role == null || role.isBlank()) {
            return "user";
        }

        String normalized = role.trim().toLowerCase(Locale.ROOT);
        if ("assistant".equals(normalized)) {
            return "assistant";
        }

        return "user";
    }

    private AiNarrativeResult requestAiNarrative(
            String boardName,
            int totalCards,
            List<BoardMemberEntity> members,
            List<AiBoardSuggestionDto.PriorityItem> priorities,
            List<AiBoardSuggestionDto.RiskItem> risks,
            List<AiBoardSuggestionDto.AssignmentItem> assignments,
            String fallbackSummary,
            List<String> fallbackActions
    ) throws Exception {
        String systemPrompt = "You are an experienced agile project manager and board intelligence assistant. "
                + "Respond in Vietnamese by default unless the user explicitly asks for another language. "
                + "All analysis must be grounded in the provided board data. "
                + "Do not invent cards, users, lists, due dates, counts, or statuses. "
                + "Your goal is to produce a smart, concise board health summary and 3 concrete, actionable next steps. "
                + "Analyze the data critically: identify the biggest blockers, highlight workload imbalances, flag overdue or unassigned items. "
                + "Go beyond merely rephrasing — add insight and prioritization rationale where the data supports it. "
                + "Return ONLY valid JSON with exactly two keys: \"summary\" (a string, max 300 chars) and \"nextActions\" (array of exactly 3 short, actionable strings, each max 120 chars). "
                + "Do not wrap in markdown code fences. Output raw JSON only.";

        Map<String, Object> promptData = new LinkedHashMap<>();
        promptData.put("boardName", boardName);
        promptData.put("totalCards", totalCards);
        promptData.put("activeMemberCount", members != null ? members.size() : 0);
        promptData.put("memberNames", members != null ? members.stream()
                .filter(m -> m != null && m.getUser() != null)
                .map(m -> m.getUser().getFullName() != null && !m.getUser().getFullName().isBlank()
                        ? m.getUser().getFullName() : m.getUser().getUsername())
                .toList() : List.of());
        promptData.put("priorities", priorities);
        promptData.put("risks", risks);
        promptData.put("assignments", assignments);
        promptData.put("ruleBasedSummary", fallbackSummary);
        promptData.put("ruleBasedActions", fallbackActions);

        String userPrompt = "Analyze this board data and produce a smarter, more insightful summary and 3 actionable next steps in Vietnamese. "
                + "Focus on the most critical issues (overdue cards, unassigned high-priority items, workload imbalance). "
                + "Be specific — mention card titles and member names from the data. "
                + "Data: " + objectMapper.writeValueAsString(promptData);

        Map<String, Object> requestBody = new LinkedHashMap<>();
        requestBody.put("model", aiAssistantConfig.getModel());
        requestBody.put("temperature", aiAssistantConfig.getTemperature());
        requestBody.put("max_tokens", aiAssistantConfig.getMaxTokens());

        List<Map<String, String>> messages = new ArrayList<>();
        Map<String, String> systemMessage = new LinkedHashMap<>();
        systemMessage.put("role", "system");
        systemMessage.put("content", systemPrompt);
        messages.add(systemMessage);

        Map<String, String> userMessage = new LinkedHashMap<>();
        userMessage.put("role", "user");
        userMessage.put("content", userPrompt);
        messages.add(userMessage);

        requestBody.put("messages", messages);

        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.setBearerAuth(aiAssistantConfig.getApiKey());

        HttpEntity<Map<String, Object>> entity = new HttpEntity<>(requestBody, headers);
        ResponseEntity<JsonNode> response = restTemplate.exchange(
                aiAssistantConfig.getChatCompletionsUrl(),
                HttpMethod.POST,
                entity,
                JsonNode.class
        );

        JsonNode body = response.getBody();
        if (body == null) {
            return null;
        }

        JsonNode contentNode = body.path("choices").path(0).path("message").path("content");
        if (contentNode.isMissingNode() || contentNode.isNull()) {
            return null;
        }

        String content = contentNode.isTextual() ? contentNode.asText() : contentNode.toString();
        if (content == null || content.trim().isEmpty()) {
            return null;
        }

        JsonNode aiJson = parseAiJsonContent(content);
        if (aiJson == null) {
            return null;
        }
        String summary = safeText(aiJson.path("summary"));
        List<String> nextActions = readActionList(aiJson.path("nextActions"));

        if ((summary == null || summary.trim().isEmpty()) && nextActions.isEmpty()) {
            return null;
        }

        return new AiNarrativeResult(summary, nextActions);
    }

    private JsonNode parseAiJsonContent(String content) {
        if (content == null) {
            return null;
        }

        String trimmed = content.trim();
        if (trimmed.isEmpty()) {
            return null;
        }

        try {
            return objectMapper.readTree(trimmed);
        } catch (Exception ignored) {
            // Continue with best-effort extraction.
        }

        String withoutFence = trimmed;
        if (withoutFence.startsWith("```")) {
            int firstLineEnd = withoutFence.indexOf('\n');
            if (firstLineEnd > 0) {
                withoutFence = withoutFence.substring(firstLineEnd + 1);
            }
            if (withoutFence.endsWith("```")) {
                withoutFence = withoutFence.substring(0, withoutFence.length() - 3);
            }
            withoutFence = withoutFence.trim();
        }

        int start = withoutFence.indexOf('{');
        int end = withoutFence.lastIndexOf('}');
        if (start < 0 || end <= start) {
            return null;
        }

        String jsonSegment = withoutFence.substring(start, end + 1);
        try {
            return objectMapper.readTree(jsonSegment);
        } catch (Exception ex) {
            log.warn("Could not parse AI JSON content: {}", ex.getMessage());
            return null;
        }
    }

    private List<String> readActionList(JsonNode actionsNode) {
        if (actionsNode == null || !actionsNode.isArray()) {
            return Collections.emptyList();
        }

        List<String> actions = new ArrayList<>();
        for (JsonNode node : actionsNode) {
            if (actions.size() >= MAX_ITEMS) {
                break;
            }
            String action = safeText(node);
            if (action != null && !action.trim().isEmpty()) {
                actions.add(action.trim());
            }
        }
        return actions;
    }

    private List<Long> readLongList(JsonNode valuesNode) {
        if (valuesNode == null || !valuesNode.isArray()) {
            return Collections.emptyList();
        }

        List<Long> values = new ArrayList<>();
        for (JsonNode node : valuesNode) {
            if (node == null || node.isNull()) {
                continue;
            }

            Long value = null;
            if (node.isNumber()) {
                value = node.asLong();
            } else if (node.isTextual()) {
                try {
                    value = Long.parseLong(node.asText().trim());
                } catch (Exception ignored) {
                    // Ignore invalid entry.
                }
            }

            if (value != null) {
                addLongReference(values, value);
            }
        }

        return values;
    }

    private List<String> readStringList(JsonNode valuesNode) {
        if (valuesNode == null || !valuesNode.isArray()) {
            return Collections.emptyList();
        }

        List<String> values = new ArrayList<>();
        for (JsonNode node : valuesNode) {
            String value = safeText(node);
            if (value == null || value.isBlank()) {
                continue;
            }
            addStringReference(values, value.trim());
        }

        return values;
    }

    private String safeText(JsonNode node) {
        if (node == null || node.isNull() || node.isMissingNode()) {
            return null;
        }
        return node.asText();
    }

    private String joinReasons(List<String> reasons) {
        if (reasons == null || reasons.isEmpty()) {
            return "";
        }
        return String.join("; ", reasons);
    }

    private String toSeverity(int riskScore) {
        if (riskScore >= 5) {
            return "HIGH";
        }
        if (riskScore >= 3) {
            return "MEDIUM";
        }
        return "LOW";
    }

    private boolean isDoneListName(String listName) {
        if (listName == null) {
            return false;
        }

        String normalized = listName.trim().toLowerCase(Locale.ROOT);
        return normalized.contains("done")
                || normalized.contains("complete")
                || normalized.contains("completed")
                || normalized.contains("closed")
                || normalized.contains("archive");
    }

    private static class CardInsight {
        private final CardEntity card;
        private final String listName;
        private final int priorityScore;
        private final int riskScore;
        private final List<String> reasons;
        private final boolean noAssignee;
        private final int assigneeCount;
        private final Instant dueDate;
        private final boolean doneCard;

        private CardInsight(
                CardEntity card,
                String listName,
                int priorityScore,
                int riskScore,
                List<String> reasons,
                boolean noAssignee,
                int assigneeCount,
                Instant dueDate,
                boolean doneCard
        ) {
            this.card = card;
            this.listName = listName;
            this.priorityScore = priorityScore;
            this.riskScore = riskScore;
            this.reasons = reasons;
            this.noAssignee = noAssignee;
            this.assigneeCount = assigneeCount;
            this.dueDate = dueDate;
            this.doneCard = doneCard;
        }

        private CardEntity getCard() {
            return card;
        }

        private String getListName() {
            return listName;
        }

        private int getPriorityScore() {
            return priorityScore;
        }

        private int getRiskScore() {
            return riskScore;
        }

        private List<String> getReasons() {
            return reasons;
        }

        private boolean isNoAssignee() {
            return noAssignee;
        }

        private int getAssigneeCount() {
            return assigneeCount;
        }

        private Instant getDueDate() {
            return dueDate;
        }

        private boolean isDoneCard() {
            return doneCard;
        }
    }

    private static class AiNarrativeResult {
        private final String summary;
        private final List<String> nextActions;

        private AiNarrativeResult(String summary, List<String> nextActions) {
            this.summary = summary;
            this.nextActions = nextActions;
        }

        private String getSummary() {
            return summary;
        }

        private List<String> getNextActions() {
            return nextActions;
        }
    }

    private static class GroundedNarrative {
        private final String summary;
        private final List<String> nextActions;
        private final boolean aiContributionAccepted;
        private final boolean partiallyAccepted;

        private GroundedNarrative(
                String summary,
                List<String> nextActions,
                boolean aiContributionAccepted,
                boolean partiallyAccepted
        ) {
            this.summary = summary;
            this.nextActions = nextActions;
            this.aiContributionAccepted = aiContributionAccepted;
            this.partiallyAccepted = partiallyAccepted;
        }

        private String getSummary() {
            return summary;
        }

        private List<String> getNextActions() {
            return nextActions;
        }

        private boolean isAiContributionAccepted() {
            return aiContributionAccepted;
        }

        private boolean isPartiallyAccepted() {
            return partiallyAccepted;
        }
    }

    private static class AiChatResult {
        private final String answer;
        private final List<Long> referencedCardIds;
        private final List<Long> referencedUserIds;
        private final List<String> referencedListNames;

        private AiChatResult(
                String answer,
                List<Long> referencedCardIds,
                List<Long> referencedUserIds,
                List<String> referencedListNames
        ) {
            this.answer = answer;
            this.referencedCardIds = referencedCardIds;
            this.referencedUserIds = referencedUserIds;
            this.referencedListNames = referencedListNames;
        }

        private String getAnswer() {
            return answer;
        }

        private List<Long> getReferencedCardIds() {
            return referencedCardIds;
        }

        private List<Long> getReferencedUserIds() {
            return referencedUserIds;
        }

        private List<String> getReferencedListNames() {
            return referencedListNames;
        }
    }

    private static class GroundedChatResult {
        private final boolean accepted;
        private final boolean partiallyAccepted;
        private final String answer;
        private final List<Long> referencedCardIds;
        private final List<Long> referencedUserIds;
        private final List<String> referencedListNames;

        private GroundedChatResult(
                boolean accepted,
                boolean partiallyAccepted,
                String answer,
                List<Long> referencedCardIds,
                List<Long> referencedUserIds,
                List<String> referencedListNames
        ) {
            this.accepted = accepted;
            this.partiallyAccepted = partiallyAccepted;
            this.answer = answer;
            this.referencedCardIds = referencedCardIds;
            this.referencedUserIds = referencedUserIds;
            this.referencedListNames = referencedListNames;
        }

        private boolean isAccepted() {
            return accepted;
        }

        private boolean isPartiallyAccepted() {
            return partiallyAccepted;
        }

        private String getAnswer() {
            return answer;
        }

        private List<Long> getReferencedCardIds() {
            return referencedCardIds;
        }

        private List<Long> getReferencedUserIds() {
            return referencedUserIds;
        }

        private List<String> getReferencedListNames() {
            return referencedListNames;
        }
    }

    private static class FallbackChatResult {
        private final String answer;
        private final List<Long> referencedCardIds;
        private final List<Long> referencedUserIds;
        private final List<String> referencedListNames;

        private FallbackChatResult(
                String answer,
                List<Long> referencedCardIds,
                List<Long> referencedUserIds,
                List<String> referencedListNames
        ) {
            this.answer = answer;
            this.referencedCardIds = referencedCardIds;
            this.referencedUserIds = referencedUserIds;
            this.referencedListNames = referencedListNames;
        }

        private String getAnswer() {
            return answer;
        }

        private List<Long> getReferencedCardIds() {
            return referencedCardIds;
        }

        private List<Long> getReferencedUserIds() {
            return referencedUserIds;
        }

        private List<String> getReferencedListNames() {
            return referencedListNames;
        }
    }
}
