package com.durakwifi.app;

import org.json.JSONArray;
import org.json.JSONObject;

import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;

public class DurakEngine {
    private static final String[] SUITS = {"S", "H", "D", "C"};
    private static final int[] RANKS_36 = {6, 7, 8, 9, 10, 11, 12, 13, 14};
    private static final int[] RANKS_24 = {9, 10, 11, 12, 13, 14};
    private static final long ROOM_TTL_MS = 6L * 3600L * 1000L;

    private final Map<String, Room> rooms = new HashMap<>();
    private final SecureRandom secureRandom = new SecureRandom();
    private final Random random = new Random();

    public static class ApiResult {
        public final int status;
        public final JSONObject body;

        public ApiResult(int status, JSONObject body) {
            this.status = status;
            this.body = body;
        }
    }

    private static class Card {
        final String id;
        final int rank;
        final String suit;

        Card(String id, int rank, String suit) {
            this.id = id;
            this.rank = rank;
            this.suit = suit;
        }

        JSONObject toJson() {
            JSONObject o = new JSONObject();
            put(o, "id", id);
            put(o, "rank", rank);
            put(o, "suit", suit);
            return o;
        }
    }

    private static class Slot {
        final Card attack;
        Card defense;

        Slot(Card attack, Card defense) {
            this.attack = attack;
            this.defense = defense;
        }

        JSONObject toJson() {
            JSONObject o = new JSONObject();
            put(o, "attack", attack.toJson());
            put(o, "defense", defense != null ? defense.toJson() : JSONObject.NULL);
            return o;
        }
    }

    private static class Player {
        final String name;
        final String token;

        Player(String name, String token) {
            this.name = name;
            this.token = token;
        }
    }

    private static class BoutInfo {
        final int id;
        final boolean took;
        final boolean passed;
        final int count;
        final int byIdx;
        final String byName;
        final List<Slot> table;

        BoutInfo(int id, boolean took, boolean passed, int count, int byIdx, String byName, List<Slot> table) {
            this.id = id;
            this.took = took;
            this.passed = passed;
            this.count = count;
            this.byIdx = byIdx;
            this.byName = byName;
            this.table = table;
        }

        JSONObject toJson() {
            JSONObject o = new JSONObject();
            put(o, "id", id);
            put(o, "took", took);
            put(o, "passed", passed);
            put(o, "count", count);
            put(o, "by_idx", byIdx);
            put(o, "by_name", byName);
            JSONArray arr = new JSONArray();
            for (Slot s : table) {
                arr.put(s.toJson());
            }
            put(o, "table", arr);
            return o;
        }
    }

    private static class Room {
        String code;
        String mode;
        int deckSize;
        boolean vsBot;
        List<Player> players = new ArrayList<>();
        String phase = "waiting";
        int version = 1;
        long updatedAt = System.currentTimeMillis();
        List<Card> deck = new ArrayList<>();
        Card trumpCard = null;
        String trumpSuit = "S";
        List<Card> hand0 = new ArrayList<>();
        List<Card> hand1 = new ArrayList<>();
        List<Slot> table = new ArrayList<>();
        int discardCount = 0;
        boolean firstDiscardDone = false;
        int attacker = 0;
        int defender = 1;
        boolean taking = false;
        Object winner = null;
        Integer loser = null;
        Set<Integer> rematchVotes = new HashSet<>();
        int boutSeq = 0;
        BoutInfo lastBout = null;
        String statusText = "Ожидание второго игрока";
        boolean botBusy = false;

        List<Card> hand(int idx) {
            return idx == 0 ? hand0 : hand1;
        }
    }

    private static void put(JSONObject obj, String key, Object val) {
        try {
            obj.put(key, val);
        } catch (Exception ignored) {
        }
    }

    private static JSONObject errObj(String msg) {
        JSONObject o = new JSONObject();
        put(o, "error", msg);
        return o;
    }

    private static int suitOrder(String suit) {
        if ("C".equals(suit)) return 0;
        if ("D".equals(suit)) return 1;
        if ("S".equals(suit)) return 2;
        return 3;
    }

    private static String rankName(int r) {
        switch (r) {
            case 11: return "В";
            case 12: return "Д";
            case 13: return "К";
            case 14: return "Т";
            default: return String.valueOf(r);
        }
    }

    private String makeToken() {
        byte[] bytes = new byte[12];
        secureRandom.nextBytes(bytes);
        StringBuilder sb = new StringBuilder(24);
        for (byte b : bytes) {
            sb.append(String.format("%02x", b & 0xff));
        }
        return sb.toString();
    }

    private String makeRoomCode() {
        while (true) {
            String code = String.valueOf(1000 + random.nextInt(9000));
            if (!rooms.containsKey(code)) {
                return code;
            }
        }
    }

    private void pruneRooms() {
        long now = System.currentTimeMillis();
        Iterator<Map.Entry<String, Room>> it = rooms.entrySet().iterator();
        while (it.hasNext()) {
            Map.Entry<String, Room> e = it.next();
            if (now - e.getValue().updatedAt > ROOM_TTL_MS) {
                it.remove();
            }
        }
    }

    private List<Card> makeDeck(int deckSize) {
        int[] ranks = deckSize == 24 ? RANKS_24 : RANKS_36;
        List<Card> deck = new ArrayList<>(ranks.length * SUITS.length);
        for (String s : SUITS) {
            for (int r : ranks) {
                deck.add(new Card(r + s, r, s));
            }
        }
        Collections.shuffle(deck, random);
        return deck;
    }

    private static void sortHand(List<Card> hand, final String trumpSuit) {
        Collections.sort(hand, new Comparator<Card>() {
            @Override
            public int compare(Card a, Card b) {
                int ta = a.suit.equals(trumpSuit) ? 1 : 0;
                int tb = b.suit.equals(trumpSuit) ? 1 : 0;
                if (ta != tb) return ta - tb;
                int sa = suitOrder(a.suit);
                int sb = suitOrder(b.suit);
                if (sa != sb) return sa - sb;
                return a.rank - b.rank;
            }
        });
    }

    private static boolean canBeat(Card atk, Card dfn, String trumpSuit) {
        if (dfn.suit.equals(atk.suit)) {
            return dfn.rank > atk.rank;
        }
        return dfn.suit.equals(trumpSuit) && !atk.suit.equals(trumpSuit);
    }

    private static int maxAttack(Room room) {
        return room.firstDiscardDone ? 6 : 5;
    }

    private static int unbeatenCount(Room room) {
        int c = 0;
        for (Slot s : room.table) {
            if (s.defense == null) c++;
        }
        return c;
    }

    private static Set<Integer> tableRanks(Room room) {
        Set<Integer> ranks = new HashSet<>();
        for (Slot s : room.table) {
            ranks.add(s.attack.rank);
            if (s.defense != null) ranks.add(s.defense.rank);
        }
        return ranks;
    }

    private static boolean canAttackCard(Room room, int pIdx, Card card) {
        if (!"playing".equals(room.phase) || pIdx != room.attacker) return false;
        if (room.table.isEmpty()) return !room.taking;
        if (room.table.size() >= maxAttack(room)) return false;
        if (unbeatenCount(room) >= room.hand(room.defender).size()) return false;
        return tableRanks(room).contains(card.rank);
    }

    private static boolean canTransferCard(Room room, int pIdx, Card card) {
        if (!"perevodnoy".equals(room.mode) || !"playing".equals(room.phase)) return false;
        if (pIdx != room.defender || room.taking || room.table.isEmpty()) return false;
        for (Slot s : room.table) {
            if (s.defense != null) return false;
        }
        if (card.rank != room.table.get(0).attack.rank) return false;
        if (room.table.size() >= maxAttack(room)) return false;
        return room.table.size() + 1 <= room.hand(room.attacker).size();
    }

    private static boolean canAttackerAddMore(Room room) {
        if (room.table.isEmpty()) return false;
        if (room.table.size() >= maxAttack(room)) return false;
        if (unbeatenCount(room) >= room.hand(room.defender).size()) return false;
        Set<Integer> ranks = tableRanks(room);
        for (Card c : room.hand(room.attacker)) {
            if (ranks.contains(c.rank)) return true;
        }
        return false;
    }

    private static int findCardIdx(List<Card> hand, String cardId) {
        if (cardId == null) return -1;
        for (int i = 0; i < hand.size(); i++) {
            if (cardId.equals(hand.get(i).id)) return i;
        }
        return -1;
    }

    private static int getPlayerIdx(Room room, String token) {
        if (token == null) return -1;
        for (int i = 0; i < room.players.size(); i++) {
            if (token.equals(room.players.get(i).token)) return i;
        }
        return -1;
    }

    private int pickFirstAttacker(Room room) {
        int bestRank = Integer.MAX_VALUE;
        int bestIdx = -1;
        for (int idx = 0; idx < 2; idx++) {
            for (Card c : room.hand(idx)) {
                if (c.suit.equals(room.trumpSuit) && c.rank < bestRank) {
                    bestRank = c.rank;
                    bestIdx = idx;
                }
            }
        }
        return bestIdx >= 0 ? bestIdx : random.nextInt(2);
    }

    private void setupGame(Room room, Integer forcedAttacker) {
        room.deck = makeDeck(room.deckSize);
        room.trumpCard = room.deck.get(0);
        room.trumpSuit = room.trumpCard.suit;
        room.hand0 = new ArrayList<>();
        room.hand1 = new ArrayList<>();
        for (int i = 0; i < 6; i++) {
            room.hand0.add(room.deck.remove(room.deck.size() - 1));
            room.hand1.add(room.deck.remove(room.deck.size() - 1));
        }
        sortHand(room.hand0, room.trumpSuit);
        sortHand(room.hand1, room.trumpSuit);

        int attacker = (forcedAttacker != null && (forcedAttacker == 0 || forcedAttacker == 1))
                ? forcedAttacker
                : pickFirstAttacker(room);
        room.table = new ArrayList<>();
        room.discardCount = 0;
        room.firstDiscardDone = false;
        room.attacker = attacker;
        room.defender = 1 - attacker;
        room.taking = false;
        room.phase = "playing";
        room.winner = null;
        room.loser = null;
        room.rematchVotes.clear();
        room.lastBout = null;
        room.statusText = "Первый ход: " + room.players.get(attacker).name;
        room.version++;
        room.updatedAt = System.currentTimeMillis();
    }

    private void drawToSix(Room room) {
        int[] order = {room.attacker, room.defender};
        for (int idx : order) {
            List<Card> h = room.hand(idx);
            while (h.size() < 6 && !room.deck.isEmpty()) {
                h.add(room.deck.remove(room.deck.size() - 1));
            }
            sortHand(h, room.trumpSuit);
        }
    }

    private void resolveBout(Room room, boolean took) {
        resolveBout(room, took, false);
    }

    private void resolveBout(Room room, boolean took, boolean passed) {
        room.boutSeq++;
        int defender = room.defender;
        int attacker = room.attacker;
        List<Slot> snap = new ArrayList<>(room.table.size());
        List<Card> cards = new ArrayList<>();
        for (Slot s : room.table) {
            snap.add(new Slot(s.attack, s.defense));
            cards.add(s.attack);
            if (s.defense != null) cards.add(s.defense);
        }

        int nextAttacker;
        if (took) {
            room.hand(defender).addAll(cards);
            sortHand(room.hand(defender), room.trumpSuit);
            room.lastBout = new BoutInfo(room.boutSeq, true, passed, cards.size(), defender, room.players.get(defender).name, snap);
            room.statusText = room.players.get(defender).name + " взял(а) " + cards.size() + " карт";
            nextAttacker = attacker;
        } else {
            room.discardCount += cards.size();
            room.firstDiscardDone = true;
            room.lastBout = new BoutInfo(room.boutSeq, false, passed, cards.size(), defender, room.players.get(defender).name, snap);
            room.statusText = "Бито! Смена хода";
            nextAttacker = defender;
        }

        room.table.clear();
        room.taking = false;
        drawToSix(room);
        room.attacker = nextAttacker;
        room.defender = 1 - nextAttacker;

        if (room.deck.isEmpty()) {
            int h0 = room.hand0.size();
            int h1 = room.hand1.size();
            if (h0 == 0 && h1 == 0) {
                room.phase = "finished";
                room.winner = "draw";
                room.loser = null;
                room.statusText = "Ничья!";
            } else if (h0 == 0) {
                room.phase = "finished";
                room.winner = 0;
                room.loser = 1;
                room.statusText = "Победа: " + room.players.get(0).name + "!";
            } else if (h1 == 0) {
                room.phase = "finished";
                room.winner = 1;
                room.loser = 0;
                room.statusText = "Победа: " + room.players.get(1).name + "!";
            }
        }

        room.version++;
        room.updatedAt = System.currentTimeMillis();
    }

    private boolean checkAutoFinishBout(Room room) {
        if (!"playing".equals(room.phase) || room.table.isEmpty()) return false;
        int unbeaten = unbeatenCount(room);
        boolean attackerEmpty = room.hand(room.attacker).isEmpty();
        boolean defenderEmpty = room.hand(room.defender).isEmpty();
        boolean tableFull = room.table.size() >= maxAttack(room);

        if (room.taking) {
            // Завершаем автоматически только по публично видимым причинам:
            // у атакующего 0 карт, стол заполнен, либо лимит карт защищающегося исчерпан.
            // Для живого игрока иначе ждём «Пас», для бота — maybeScheduleBot() с паузой 750 мс.
            boolean defenderLimitReached = unbeaten >= room.hand(room.defender).size();
            if (attackerEmpty || tableFull || defenderLimitReached) {
                resolveBout(room, true);
                return true;
            }
        } else if (unbeaten == 0) {
            // Не вызываем resolveBout(false) по !canAttackerAddMore(), чтобы не палить руку.
            // Авто-«Бито» только если это и так видно всем (0 карт или лимит стола).
            // Для бота ход «pass» выполнит maybeScheduleBot() с паузой 750 мс.
            if (attackerEmpty || defenderEmpty || tableFull) {
                resolveBout(room, false);
                return true;
            }
        }
        return false;
    }

    private static int cardValue(Card c, String trumpSuit) {
        return c.rank + (c.suit.equals(trumpSuit) ? 20 : 0);
    }

    private JSONObject chooseBotMove(Room room) {
        final int bot = 1;
        final String trump = room.trumpSuit;
        List<Card> hand = room.hand(bot);
        if (hand.isEmpty() || !"playing".equals(room.phase)) return null;

        if (room.defender == bot && !room.taking) {
            int firstIdx = -1;
            Card firstAtk = null;
            boolean anyDefended = false;
            for (int i = 0; i < room.table.size(); i++) {
                Slot s = room.table.get(i);
                if (s.defense != null) {
                    anyDefended = true;
                } else if (firstIdx < 0) {
                    firstIdx = i;
                    firstAtk = s.attack;
                }
            }
            if (firstIdx < 0) return null;

            if ("perevodnoy".equals(room.mode) && !anyDefended) {
                List<Card> transfers = new ArrayList<>();
                for (Card c : hand) {
                    if (canTransferCard(room, bot, c)) transfers.add(c);
                }
                if (!transfers.isEmpty()) {
                    Card pick = null;
                    for (Card c : transfers) {
                        if (!c.suit.equals(trump)) {
                            pick = c;
                            break;
                        }
                    }
                    if (pick == null && room.deck.size() <= 4) {
                        pick = transfers.get(0);
                    }
                    if (pick != null) {
                        JSONObject mv = new JSONObject();
                        put(mv, "action", "transfer");
                        put(mv, "card_id", pick.id);
                        return mv;
                    }
                }
            }

            List<Card> options = new ArrayList<>();
            for (Card c : hand) {
                if (canBeat(firstAtk, c, trump)) options.add(c);
            }
            if (options.isEmpty()) {
                JSONObject mv = new JSONObject();
                put(mv, "action", "take");
                return mv;
            }
            Collections.sort(options, new Comparator<Card>() {
                @Override
                public int compare(Card a, Card b) {
                    return cardValue(a, trump) - cardValue(b, trump);
                }
            });
            Card best = options.get(0);
            if (room.deck.size() > 8 && best.suit.equals(trump) && !firstAtk.suit.equals(trump) && best.rank >= 12) {
                JSONObject mv = new JSONObject();
                put(mv, "action", "take");
                return mv;
            }
            JSONObject mv = new JSONObject();
            put(mv, "action", "defend");
            put(mv, "card_id", best.id);
            put(mv, "slot_idx", firstIdx);
            return mv;
        }

        if (room.attacker == bot) {
            if (room.table.isEmpty()) {
                if (!room.taking) {
                    Card pick = hand.get(0);
                    for (Card c : hand) {
                        if (cardValue(c, trump) < cardValue(pick, trump)) pick = c;
                    }
                    JSONObject mv = new JSONObject();
                    put(mv, "action", "attack");
                    put(mv, "card_id", pick.id);
                    return mv;
                }
                return null;
            }

            if (canAttackerAddMore(room)) {
                List<Card> cands = new ArrayList<>();
                for (Card c : hand) {
                    if (canAttackCard(room, bot, c)) cands.add(c);
                }
                if (!cands.isEmpty()) {
                    Collections.sort(cands, new Comparator<Card>() {
                        @Override
                        public int compare(Card a, Card b) {
                            return cardValue(a, trump) - cardValue(b, trump);
                        }
                    });
                    Card low = cands.get(0);
                    boolean isTrump = low.suit.equals(trump);
                    if (!isTrump && (low.rank <= 11 || room.deck.isEmpty() || room.hand0.size() <= 3)) {
                        JSONObject mv = new JSONObject();
                        put(mv, "action", "attack");
                        put(mv, "card_id", low.id);
                        return mv;
                    }
                    if (isTrump && room.deck.isEmpty() && (low.rank <= 10 || hand.size() <= 2)) {
                        JSONObject mv = new JSONObject();
                        put(mv, "action", "attack");
                        put(mv, "card_id", low.id);
                        return mv;
                    }
                }
            }

            if (room.taking || unbeatenCount(room) == 0) {
                JSONObject mv = new JSONObject();
                put(mv, "action", "pass");
                return mv;
            }
        }
        return null;
    }

    private void maybeScheduleBot(final Room room) {
        maybeScheduleBot(room, 750);
    }

    private void maybeScheduleBot(final Room room, final int delayMs) {
        if (!room.vsBot || !"playing".equals(room.phase) || room.botBusy) return;
        boolean needsBot =
                (room.attacker == 1 && (room.table.isEmpty() || room.taking || unbeatenCount(room) == 0))
                        || (room.defender == 1 && !room.taking && unbeatenCount(room) > 0);
        if (!needsBot) return;
        room.botBusy = true;
        final String code = room.code;
        final int wait = Math.max(200, delayMs);
        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    Thread.sleep(wait);
                } catch (InterruptedException ignored) {
                    return;
                }
                synchronized (DurakEngine.this) {
                    Room r = rooms.get(code);
                    if (r == null) return;
                    r.botBusy = false;
                    if (!r.vsBot || !"playing".equals(r.phase)) return;
                    JSONObject mv = chooseBotMove(r);
                    if (mv != null) {
                        applyActionLocked(r, 1, mv);
                    }
                }
            }
        });
        t.setDaemon(true);
        t.start();
    }

    private String applyActionLocked(Room room, int pIdx, JSONObject data) {
        String action = data.optString("action", "");
        if (!"playing".equals(room.phase)) {
            if ("rematch".equals(action) && "finished".equals(room.phase)) {
                if (room.vsBot) {
                    Integer nxt = (room.winner instanceof Integer) ? (Integer) room.winner : null;
                    setupGame(room, nxt);
                    maybeScheduleBot(room);
                    return null;
                }
                room.rematchVotes.add(pIdx);
                room.version++;
                room.updatedAt = System.currentTimeMillis();
                if (room.rematchVotes.size() >= 2) {
                    Integer nxt = (room.winner instanceof Integer) ? (Integer) room.winner : null;
                    setupGame(room, nxt);
                }
                return null;
            }
            return "Игра сейчас не идёт";
        }

        List<Card> hand = room.hand(pIdx);

        if ("attack".equals(action)) {
            String cid = data.optString("card_id", "");
            int ci = findCardIdx(hand, cid);
            if (ci < 0) return "Карта не найдена";
            Card card = hand.get(ci);
            if (!canAttackCard(room, pIdx, card)) return "Этой картой сейчас нельзя сходить";
            hand.remove(ci);
            room.table.add(new Slot(card, null));
            room.statusText = room.players.get(pIdx).name + ": " + rankName(card.rank);
            room.version++;
            room.updatedAt = System.currentTimeMillis();
            boolean resolved = room.taking && checkAutoFinishBout(room);
            maybeScheduleBot(room, resolved ? 1150 : 750);
            return null;
        }

        if ("transfer".equals(action)) {
            String cid = data.optString("card_id", "");
            int ci = findCardIdx(hand, cid);
            if (ci < 0) return "Карта не найдена";
            Card card = hand.get(ci);
            if (!canTransferCard(room, pIdx, card)) return "Нельзя перевести эту карту";
            hand.remove(ci);
            room.table.add(new Slot(card, null));
            int tmp = room.attacker;
            room.attacker = room.defender;
            room.defender = tmp;
            room.statusText = room.players.get(pIdx).name + " перевёл(а)!";
            room.version++;
            room.updatedAt = System.currentTimeMillis();
            maybeScheduleBot(room);
            return null;
        }

        if ("defend".equals(action)) {
            if (pIdx != room.defender || room.taking) return "Сейчас не ваша защита";
            String cid = data.optString("card_id", "");
            int ci = findCardIdx(hand, cid);
            if (ci < 0) return "Карта не найдена";
            Card card = hand.get(ci);
            int slotIdx = data.has("slot_idx") && !data.isNull("slot_idx") ? data.optInt("slot_idx", -1) : -1;
            if (slotIdx < 0) {
                for (int i = 0; i < room.table.size(); i++) {
                    Slot s = room.table.get(i);
                    if (s.defense == null && canBeat(s.attack, card, room.trumpSuit)) {
                        slotIdx = i;
                        break;
                    }
                }
            }
            if (slotIdx < 0 || slotIdx >= room.table.size()) return "Нечего бить этой картой";
            Slot slot = room.table.get(slotIdx);
            if (slot.defense != null) return "Эта карта уже побита";
            if (!canBeat(slot.attack, card, room.trumpSuit)) return "Эта карта слабее";
            hand.remove(ci);
            slot.defense = card;
            room.version++;
            room.updatedAt = System.currentTimeMillis();
            boolean resolved = checkAutoFinishBout(room);
            maybeScheduleBot(room, resolved ? 1150 : 750);
            return null;
        }

        if ("take".equals(action)) {
            if (pIdx != room.defender || room.taking || unbeatenCount(room) == 0) return "Сейчас нельзя взять";
            room.taking = true;
            room.statusText = room.players.get(pIdx).name + " берёт карты";
            room.version++;
            room.updatedAt = System.currentTimeMillis();
            boolean resolved = checkAutoFinishBout(room);
            maybeScheduleBot(room, resolved ? 1150 : 750);
            return null;
        }

        if ("pass".equals(action)) {
            if (pIdx != room.attacker || room.table.isEmpty()) return "Сейчас нельзя завершить ход";
            if (room.taking) {
                resolveBout(room, true, true);
                maybeScheduleBot(room, 1150);
                return null;
            }
            if (unbeatenCount(room) == 0) {
                resolveBout(room, false, true);
                maybeScheduleBot(room, 1150);
                return null;
            }
            return "Не все карты побиты";
        }

        return "Неизвестное действие";
    }

    private JSONObject getPublicState(Room room, int pIdx) {
        int opp = 1 - pIdx;
        Player me = room.players.get(pIdx);
        Player oppPlayer = opp < room.players.size() ? room.players.get(opp) : null;
        boolean playing = !"waiting".equals(room.phase);

        JSONObject o = new JSONObject();
        put(o, "code", room.code);
        put(o, "version", room.version);
        put(o, "mode", room.mode);
        put(o, "deck_size", room.deckSize);
        put(o, "vs_bot", room.vsBot);
        put(o, "phase", room.phase);
        put(o, "my_idx", pIdx);
        put(o, "my_name", me.name);
        put(o, "opp_name", oppPlayer != null ? oppPlayer.name : JSONObject.NULL);
        put(o, "opp_hand_count", playing ? room.hand(opp).size() : 0);

        JSONArray myHandArr = new JSONArray();
        if (playing) {
            for (Card c : room.hand(pIdx)) myHandArr.put(c.toJson());
        }
        put(o, "my_hand", myHandArr);
        put(o, "deck_count", playing ? room.deck.size() : 0);
        put(o, "trump_card", (playing && !room.deck.isEmpty() && room.trumpCard != null) ? room.trumpCard.toJson() : JSONObject.NULL);
        put(o, "trump_suit", room.trumpSuit);
        put(o, "discard_count", room.discardCount);

        JSONArray tableArr = new JSONArray();
        for (Slot s : room.table) tableArr.put(s.toJson());
        put(o, "table", tableArr);

        put(o, "attacker", room.attacker);
        put(o, "defender", room.defender);
        put(o, "taking", room.taking);
        put(o, "max_attack", playing ? maxAttack(room) : 5);
        put(o, "winner", room.winner != null ? room.winner : JSONObject.NULL);
        put(o, "loser", room.loser != null ? room.loser : JSONObject.NULL);
        put(o, "rematch_voted", room.rematchVotes.contains(pIdx));
        put(o, "rematch_count", room.rematchVotes.size());
        put(o, "status_text", room.statusText);
        put(o, "last_bout", room.lastBout != null ? room.lastBout.toJson() : JSONObject.NULL);
        return o;
    }

    public synchronized int countWaitingRooms() {
        pruneRooms();
        int cnt = 0;
        for (Room r : rooms.values()) {
            if ("waiting".equals(r.phase) && !r.vsBot && !r.players.isEmpty()) cnt++;
        }
        return cnt;
    }

    public synchronized ApiResult listRooms() {
        pruneRooms();
        List<Room> waiting = new ArrayList<>();
        for (Room r : rooms.values()) {
            if ("waiting".equals(r.phase) && !r.vsBot && !r.players.isEmpty()) {
                waiting.add(r);
            }
        }
        Collections.sort(waiting, new Comparator<Room>() {
            @Override
            public int compare(Room a, Room b) {
                return a.code.compareTo(b.code);
            }
        });
        JSONArray arr = new JSONArray();
        for (Room r : waiting) {
            JSONObject item = new JSONObject();
            put(item, "code", r.code);
            put(item, "host_name", r.players.get(0).name);
            put(item, "mode", r.mode);
            put(item, "deck_size", r.deckSize);
            arr.put(item);
        }
        JSONObject res = new JSONObject();
        put(res, "rooms", arr);
        return new ApiResult(200, res);
    }

    public synchronized ApiResult createRoom(JSONObject data) {
        pruneRooms();
        String name = data.optString("name", "").trim();
        if (name.isEmpty()) name = "Игрок 1";
        if (name.length() > 16) name = name.substring(0, 16);
        String mode = data.optString("mode", "podkidnoy");
        if (!"perevodnoy".equals(mode)) mode = "podkidnoy";
        int deckSize = data.optInt("deck_size", 36) == 24 ? 24 : 36;
        boolean vsBot = data.optBoolean("vs_bot", false);

        String token = makeToken();
        Room room = new Room();
        room.code = makeRoomCode();
        room.mode = mode;
        room.deckSize = deckSize;
        room.vsBot = vsBot;
        room.players.add(new Player(name, token));
        room.updatedAt = System.currentTimeMillis();

        if (vsBot) {
            room.players.add(new Player("Бот", "__BOT__"));
            setupGame(room, null);
            maybeScheduleBot(room);
        }
        rooms.put(room.code, room);

        JSONObject res = new JSONObject();
        put(res, "code", room.code);
        put(res, "token", token);
        put(res, "state", getPublicState(room, 0));
        return new ApiResult(200, res);
    }

    public synchronized ApiResult joinRoom(JSONObject data) {
        String code = data.optString("code", "").trim();
        String name = data.optString("name", "").trim();
        if (name.isEmpty()) name = "Игрок 2";
        if (name.length() > 16) name = name.substring(0, 16);

        Room room = rooms.get(code);
        if (room == null) return new ApiResult(404, errObj("Комната не найдена"));
        if (!"waiting".equals(room.phase) || room.players.size() >= 2) {
            return new ApiResult(409, errObj("Комната уже заполнена"));
        }
        String token = makeToken();
        room.players.add(new Player(name, token));
        setupGame(room, null);

        JSONObject res = new JSONObject();
        put(res, "code", room.code);
        put(res, "token", token);
        put(res, "state", getPublicState(room, 1));
        return new ApiResult(200, res);
    }

    public synchronized ApiResult getState(String code, String token, int clientVersion) {
        Room room = rooms.get(code);
        if (room == null) return new ApiResult(404, errObj("Комната не найдена"));
        int pIdx = getPlayerIdx(room, token);
        if (pIdx < 0) return new ApiResult(403, errObj("Игрок не найден"));
        if (room.version == clientVersion) {
            JSONObject res = new JSONObject();
            put(res, "unchanged", true);
            put(res, "version", room.version);
            return new ApiResult(200, res);
        }
        JSONObject res = new JSONObject();
        put(res, "unchanged", false);
        put(res, "state", getPublicState(room, pIdx));
        return new ApiResult(200, res);
    }

    public synchronized ApiResult applyAction(JSONObject data) {
        String code = data.optString("code", "").trim();
        String token = data.optString("token", "").trim();
        Room room = rooms.get(code);
        if (room == null) return new ApiResult(404, errObj("Комната не найдена"));
        int pIdx = getPlayerIdx(room, token);
        if (pIdx < 0) return new ApiResult(403, errObj("Игрок не найден"));
        String err = applyActionLocked(room, pIdx, data);
        if (err != null) return new ApiResult(400, errObj(err));
        JSONObject res = new JSONObject();
        put(res, "ok", true);
        put(res, "state", getPublicState(room, pIdx));
        return new ApiResult(200, res);
    }

    public synchronized ApiResult leaveRoom(JSONObject data) {
        String code = data.optString("code", "").trim();
        String token = data.optString("token", "").trim();
        Room room = rooms.get(code);
        if (room != null && getPlayerIdx(room, token) >= 0) {
            rooms.remove(code);
        }
        JSONObject res = new JSONObject();
        put(res, "ok", true);
        return new ApiResult(200, res);
    }
}
