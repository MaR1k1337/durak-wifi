using System.Security.Cryptography;
using System.Text.Json.Nodes;

namespace DurakWiFi.Desktop;

public sealed class DurakEngine
{
    private static readonly string[] Suits = { "S", "H", "D", "C" };
    private static readonly int[] Ranks36 = { 6, 7, 8, 9, 10, 11, 12, 13, 14 };
    private static readonly int[] Ranks24 = { 9, 10, 11, 12, 13, 14 };
    private const long RoomTtlMs = 6L * 3600L * 1000L;

    private readonly object _lock = new();
    private readonly Dictionary<string, Room> _rooms = new();
    private readonly Random _random = new();

    public sealed class ApiResult
    {
        public int Status { get; }
        public JsonObject Body { get; }

        public ApiResult(int status, JsonObject body)
        {
            Status = status;
            Body = body;
        }
    }

    private sealed class Card
    {
        public string Id { get; }
        public int Rank { get; }
        public string Suit { get; }

        public Card(string id, int rank, string suit)
        {
            Id = id;
            Rank = rank;
            Suit = suit;
        }

        public JsonObject ToJson() => new()
        {
            ["id"] = Id,
            ["rank"] = Rank,
            ["suit"] = Suit
        };
    }

    private sealed class Slot
    {
        public Card Attack { get; }
        public Card? Defense { get; set; }

        public Slot(Card attack, Card? defense)
        {
            Attack = attack;
            Defense = defense;
        }

        public JsonObject ToJson() => new()
        {
            ["attack"] = Attack.ToJson(),
            ["defense"] = Defense is not null ? Defense.ToJson() : null
        };
    }

    private sealed class Player
    {
        public string Name { get; }
        public string Token { get; }

        public Player(string name, string token)
        {
            Name = name;
            Token = token;
        }
    }

    private sealed class BoutInfo
    {
        public int Id { get; }
        public bool Took { get; }
        public bool Passed { get; }
        public int Count { get; }
        public int ByIdx { get; }
        public string ByName { get; }
        public List<Slot> Table { get; }

        public BoutInfo(int id, bool took, bool passed, int count, int byIdx, string byName, List<Slot> table)
        {
            Id = id;
            Took = took;
            Passed = passed;
            Count = count;
            ByIdx = byIdx;
            ByName = byName;
            Table = table;
        }

        public JsonObject ToJson()
        {
            var arr = new JsonArray();
            foreach (var s in Table) arr.Add(s.ToJson());
            return new JsonObject
            {
                ["id"] = Id,
                ["took"] = Took,
                ["passed"] = Passed,
                ["count"] = Count,
                ["by_idx"] = ByIdx,
                ["by_name"] = ByName,
                ["table"] = arr
            };
        }
    }

    private sealed class Room
    {
        public string Code = "";
        public string Mode = "podkidnoy";
        public int DeckSize = 36;
        public bool VsBot;
        public List<Player> Players = new();
        public string Phase = "waiting";
        public int Version = 1;
        public long UpdatedAt = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds();
        public List<Card> Deck = new();
        public Card? TrumpCard;
        public string TrumpSuit = "S";
        public List<Card> Hand0 = new();
        public List<Card> Hand1 = new();
        public List<Slot> Table = new();
        public int DiscardCount;
        public bool FirstDiscardDone;
        public int Attacker;
        public int Defender = 1;
        public bool Taking;
        public object? Winner;
        public int? Loser;
        public HashSet<int> RematchVotes = new();
        public int BoutSeq;
        public BoutInfo? LastBout;
        public string StatusText = "Ожидание второго игрока";
        public bool BotBusy;

        public List<Card> Hand(int idx) => idx == 0 ? Hand0 : Hand1;
    }

    private static JsonObject ErrObj(string msg) => new() { ["error"] = msg };

    private static int SuitOrder(string suit) => suit switch
    {
        "C" => 0,
        "D" => 1,
        "S" => 2,
        _ => 3
    };

    private static string RankName(int r) => r switch
    {
        11 => "В",
        12 => "Д",
        13 => "К",
        14 => "Т",
        _ => r.ToString()
    };

    private static string MakeToken()
    {
        Span<byte> bytes = stackalloc byte[12];
        RandomNumberGenerator.Fill(bytes);
        return Convert.ToHexString(bytes).ToLowerInvariant();
    }

    private string MakeRoomCode()
    {
        while (true)
        {
            var code = _random.Next(1000, 10000).ToString();
            if (!_rooms.ContainsKey(code)) return code;
        }
    }

    private void PruneRooms()
    {
        long now = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds();
        var stale = _rooms.Where(kv => now - kv.Value.UpdatedAt > RoomTtlMs).Select(kv => kv.Key).ToList();
        foreach (var k in stale) _rooms.Remove(k);
    }

    private List<Card> MakeDeck(int deckSize)
    {
        var ranks = deckSize == 24 ? Ranks24 : Ranks36;
        var deck = new List<Card>(ranks.Length * Suits.Length);
        foreach (var s in Suits)
            foreach (var r in ranks)
                deck.Add(new Card(r + s, r, s));

        for (int i = deck.Count - 1; i > 0; i--)
        {
            int j = _random.Next(i + 1);
            (deck[i], deck[j]) = (deck[j], deck[i]);
        }
        return deck;
    }

    private static void SortHand(List<Card> hand, string trumpSuit)
    {
        hand.Sort((a, b) =>
        {
            int ta = a.Suit == trumpSuit ? 1 : 0;
            int tb = b.Suit == trumpSuit ? 1 : 0;
            if (ta != tb) return ta - tb;
            int sa = SuitOrder(a.Suit);
            int sb = SuitOrder(b.Suit);
            if (sa != sb) return sa - sb;
            return a.Rank - b.Rank;
        });
    }

    private static bool CanBeat(Card atk, Card dfn, string trumpSuit)
    {
        if (dfn.Suit == atk.Suit) return dfn.Rank > atk.Rank;
        return dfn.Suit == trumpSuit && atk.Suit != trumpSuit;
    }

    private static int MaxAttack(Room room) => room.FirstDiscardDone ? 6 : 5;

    private static int UnbeatenCount(Room room)
    {
        int c = 0;
        foreach (var s in room.Table)
            if (s.Defense is null) c++;
        return c;
    }

    private static HashSet<int> TableRanks(Room room)
    {
        var set = new HashSet<int>();
        foreach (var s in room.Table)
        {
            set.Add(s.Attack.Rank);
            if (s.Defense is not null) set.Add(s.Defense.Rank);
        }
        return set;
    }

    private static bool CanAttackCard(Room room, int pIdx, Card card)
    {
        if (room.Phase != "playing" || pIdx != room.Attacker) return false;
        if (room.Table.Count == 0) return !room.Taking;
        if (room.Table.Count >= MaxAttack(room)) return false;
        if (UnbeatenCount(room) >= room.Hand(room.Defender).Count) return false;
        return TableRanks(room).Contains(card.Rank);
    }

    private static bool CanTransferCard(Room room, int pIdx, Card card)
    {
        if (room.Mode != "perevodnoy" || room.Phase != "playing") return false;
        if (pIdx != room.Defender || room.Taking || room.Table.Count == 0) return false;
        foreach (var s in room.Table)
            if (s.Defense is not null) return false;
        if (card.Rank != room.Table[0].Attack.Rank) return false;
        if (room.Table.Count >= MaxAttack(room)) return false;
        return room.Table.Count + 1 <= room.Hand(room.Attacker).Count;
    }

    private static bool CanAttackerAddMore(Room room)
    {
        if (room.Table.Count == 0) return false;
        if (room.Table.Count >= MaxAttack(room)) return false;
        if (UnbeatenCount(room) >= room.Hand(room.Defender).Count) return false;
        var ranks = TableRanks(room);
        foreach (var c in room.Hand(room.Attacker))
            if (ranks.Contains(c.Rank)) return true;
        return false;
    }

    private static int FindCardIdx(List<Card> hand, string? cardId)
    {
        if (string.IsNullOrEmpty(cardId)) return -1;
        for (int i = 0; i < hand.Count; i++)
            if (hand[i].Id == cardId) return i;
        return -1;
    }

    private static int GetPlayerIdx(Room room, string? token)
    {
        if (string.IsNullOrEmpty(token)) return -1;
        for (int i = 0; i < room.Players.Count; i++)
            if (room.Players[i].Token == token) return i;
        return -1;
    }

    private int PickFirstAttacker(Room room)
    {
        int bestRank = int.MaxValue;
        int bestIdx = -1;
        for (int idx = 0; idx < 2; idx++)
        {
            foreach (var c in room.Hand(idx))
            {
                if (c.Suit == room.TrumpSuit && c.Rank < bestRank)
                {
                    bestRank = c.Rank;
                    bestIdx = idx;
                }
            }
        }
        return bestIdx >= 0 ? bestIdx : _random.Next(2);
    }

    private void SetupGame(Room room, int? forcedAttacker)
    {
        room.Deck = MakeDeck(room.DeckSize);
        room.TrumpCard = room.Deck[0];
        room.TrumpSuit = room.TrumpCard.Suit;
        room.Hand0 = new List<Card>();
        room.Hand1 = new List<Card>();
        for (int i = 0; i < 6; i++)
        {
            room.Hand0.Add(room.Deck[^1]);
            room.Deck.RemoveAt(room.Deck.Count - 1);
            room.Hand1.Add(room.Deck[^1]);
            room.Deck.RemoveAt(room.Deck.Count - 1);
        }
        SortHand(room.Hand0, room.TrumpSuit);
        SortHand(room.Hand1, room.TrumpSuit);

        int attacker = forcedAttacker is 0 or 1 ? forcedAttacker.Value : PickFirstAttacker(room);
        room.Table = new List<Slot>();
        room.DiscardCount = 0;
        room.FirstDiscardDone = false;
        room.Attacker = attacker;
        room.Defender = 1 - attacker;
        room.Taking = false;
        room.Phase = "playing";
        room.Winner = null;
        room.Loser = null;
        room.RematchVotes.Clear();
        room.LastBout = null;
        room.StatusText = "Первый ход: " + room.Players[attacker].Name;
        room.Version++;
        room.UpdatedAt = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds();
    }

    private static void DrawToSix(Room room)
    {
        int[] order = { room.Attacker, room.Defender };
        foreach (int idx in order)
        {
            var h = room.Hand(idx);
            while (h.Count < 6 && room.Deck.Count > 0)
            {
                h.Add(room.Deck[^1]);
                room.Deck.RemoveAt(room.Deck.Count - 1);
            }
            SortHand(h, room.TrumpSuit);
        }
    }

    private static void ResolveBout(Room room, bool took, bool passed = false)
    {
        room.BoutSeq++;
        int defender = room.Defender;
        int attacker = room.Attacker;
        var snap = new List<Slot>(room.Table.Count);
        var cards = new List<Card>();
        foreach (var s in room.Table)
        {
            snap.Add(new Slot(s.Attack, s.Defense));
            cards.Add(s.Attack);
            if (s.Defense is not null) cards.Add(s.Defense);
        }

        int nextAttacker;
        if (took)
        {
            room.Hand(defender).AddRange(cards);
            SortHand(room.Hand(defender), room.TrumpSuit);
            room.LastBout = new BoutInfo(room.BoutSeq, true, passed, cards.Count, defender, room.Players[defender].Name, snap);
            room.StatusText = $"{room.Players[defender].Name} взял(а) {cards.Count} карт";
            nextAttacker = attacker;
        }
        else
        {
            room.DiscardCount += cards.Count;
            room.FirstDiscardDone = true;
            room.LastBout = new BoutInfo(room.BoutSeq, false, passed, cards.Count, defender, room.Players[defender].Name, snap);
            room.StatusText = "Бито! Смена хода";
            nextAttacker = defender;
        }

        room.Table.Clear();
        room.Taking = false;
        DrawToSix(room);
        room.Attacker = nextAttacker;
        room.Defender = 1 - nextAttacker;

        if (room.Deck.Count == 0)
        {
            int h0 = room.Hand0.Count;
            int h1 = room.Hand1.Count;
            if (h0 == 0 && h1 == 0)
            {
                room.Phase = "finished";
                room.Winner = "draw";
                room.Loser = null;
                room.StatusText = "Ничья!";
            }
            else if (h0 == 0)
            {
                room.Phase = "finished";
                room.Winner = 0;
                room.Loser = 1;
                room.StatusText = $"Победа: {room.Players[0].Name}!";
            }
            else if (h1 == 0)
            {
                room.Phase = "finished";
                room.Winner = 1;
                room.Loser = 0;
                room.StatusText = $"Победа: {room.Players[1].Name}!";
            }
        }

        room.Version++;
        room.UpdatedAt = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds();
    }

    private static bool CheckAutoFinishBout(Room room)
    {
        if (room.Phase != "playing" || room.Table.Count == 0) return false;
        int unbeaten = UnbeatenCount(room);
        bool attackerEmpty = room.Hand(room.Attacker).Count == 0;
        bool defenderEmpty = room.Hand(room.Defender).Count == 0;
        bool tableFull = room.Table.Count >= MaxAttack(room);

        if (room.Taking)
        {
            bool defenderLimitReached = unbeaten >= room.Hand(room.Defender).Count;
            if (attackerEmpty || tableFull || defenderLimitReached)
            {
                ResolveBout(room, true);
                return true;
            }
        }
        else if (unbeaten == 0)
        {
            // Авто-«Бито» только по публично видимым причинам (не палим руку игрока).
            if (attackerEmpty || defenderEmpty || tableFull)
            {
                ResolveBout(room, false);
                return true;
            }
        }
        return false;
    }

    private static int CardValue(Card c, string trumpSuit) => c.Rank + (c.Suit == trumpSuit ? 20 : 0);

    private static JsonObject? ChooseBotMove(Room room)
    {
        const int bot = 1;
        string trump = room.TrumpSuit;
        var hand = room.Hand(bot);
        if (hand.Count == 0 || room.Phase != "playing") return null;

        if (room.Defender == bot && !room.Taking)
        {
            int firstIdx = -1;
            Card? firstAtk = null;
            bool anyDefended = false;
            for (int i = 0; i < room.Table.Count; i++)
            {
                var s = room.Table[i];
                if (s.Defense is not null) anyDefended = true;
                else if (firstIdx < 0)
                {
                    firstIdx = i;
                    firstAtk = s.Attack;
                }
            }
            if (firstIdx < 0 || firstAtk is null) return null;

            if (room.Mode == "perevodnoy" && !anyDefended)
            {
                var transfers = hand.Where(c => CanTransferCard(room, bot, c)).ToList();
                if (transfers.Count > 0)
                {
                    Card? pick = transfers.FirstOrDefault(c => c.Suit != trump);
                    if (pick is null && room.Deck.Count <= 4) pick = transfers[0];
                    if (pick is not null)
                    {
                        return new JsonObject { ["action"] = "transfer", ["card_id"] = pick.Id };
                    }
                }
            }

            var options = hand.Where(c => CanBeat(firstAtk, c, trump)).OrderBy(c => CardValue(c, trump)).ToList();
            if (options.Count == 0) return new JsonObject { ["action"] = "take" };

            var best = options[0];
            if (room.Deck.Count > 8 && best.Suit == trump && firstAtk.Suit != trump && best.Rank >= 12)
                return new JsonObject { ["action"] = "take" };

            return new JsonObject
            {
                ["action"] = "defend",
                ["card_id"] = best.Id,
                ["slot_idx"] = firstIdx
            };
        }

        if (room.Attacker == bot)
        {
            if (room.Table.Count == 0)
            {
                if (!room.Taking)
                {
                    var pick = hand.OrderBy(c => CardValue(c, trump)).First();
                    return new JsonObject { ["action"] = "attack", ["card_id"] = pick.Id };
                }
                return null;
            }

            if (CanAttackerAddMore(room))
            {
                var cands = hand.Where(c => CanAttackCard(room, bot, c)).OrderBy(c => CardValue(c, trump)).ToList();
                if (cands.Count > 0)
                {
                    var low = cands[0];
                    bool isTrump = low.Suit == trump;
                    if (!isTrump && (low.Rank <= 11 || room.Deck.Count == 0 || room.Hand0.Count <= 3))
                        return new JsonObject { ["action"] = "attack", ["card_id"] = low.Id };
                    if (isTrump && room.Deck.Count == 0 && (low.Rank <= 10 || hand.Count <= 2))
                        return new JsonObject { ["action"] = "attack", ["card_id"] = low.Id };
                }
            }

            if (room.Taking || UnbeatenCount(room) == 0)
                return new JsonObject { ["action"] = "pass" };
        }
        return null;
    }

    private void MaybeScheduleBot(Room room, int delayMs = 750)
    {
        if (!room.VsBot || room.Phase != "playing" || room.BotBusy) return;
        bool needsBot =
            (room.Attacker == 1 && (room.Table.Count == 0 || room.Taking || UnbeatenCount(room) == 0))
            || (room.Defender == 1 && !room.Taking && UnbeatenCount(room) > 0);
        if (!needsBot) return;

        room.BotBusy = true;
        string code = room.Code;
        int wait = Math.Max(200, delayMs);

        Task.Run(async () =>
        {
            await Task.Delay(wait);
            lock (_lock)
            {
                if (!_rooms.TryGetValue(code, out var r)) return;
                r.BotBusy = false;
                if (!r.VsBot || r.Phase != "playing") return;
                var mv = ChooseBotMove(r);
                if (mv is not null) ApplyActionLocked(r, 1, mv);
            }
        });
    }

    private static string OptString(JsonObject obj, string key, string fallback = "")
    {
        if (!obj.TryGetPropertyValue(key, out var node) || node is null) return fallback;
        try { return node.ToString(); } catch { return fallback; }
    }

    private static int OptInt(JsonObject obj, string key, int fallback = 0)
    {
        if (!obj.TryGetPropertyValue(key, out var node) || node is null) return fallback;
        if (node is JsonValue v)
        {
            if (v.TryGetValue<int>(out var i)) return i;
            if (int.TryParse(v.ToString(), out var p)) return p;
        }
        return fallback;
    }

    private static bool OptBool(JsonObject obj, string key, bool fallback = false)
    {
        if (!obj.TryGetPropertyValue(key, out var node) || node is null) return fallback;
        if (node is JsonValue v)
        {
            if (v.TryGetValue<bool>(out var b)) return b;
            if (bool.TryParse(v.ToString(), out var p)) return p;
        }
        return fallback;
    }

    private string? ApplyActionLocked(Room room, int pIdx, JsonObject data)
    {
        string action = OptString(data, "action");
        if (room.Phase != "playing")
        {
            if (action == "rematch" && room.Phase == "finished")
            {
                if (room.VsBot)
                {
                    int? nxt = room.Winner is int w ? w : null;
                    SetupGame(room, nxt);
                    MaybeScheduleBot(room);
                    return null;
                }
                room.RematchVotes.Add(pIdx);
                room.Version++;
                room.UpdatedAt = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds();
                if (room.RematchVotes.Count >= 2)
                {
                    int? nxt = room.Winner is int w ? w : null;
                    SetupGame(room, nxt);
                }
                return null;
            }
            return "Игра сейчас не идёт";
        }

        var hand = room.Hand(pIdx);

        if (action == "attack")
        {
            string cid = OptString(data, "card_id");
            int ci = FindCardIdx(hand, cid);
            if (ci < 0) return "Карта не найдена";
            var card = hand[ci];
            if (!CanAttackCard(room, pIdx, card)) return "Этой картой сейчас нельзя сходить";
            hand.RemoveAt(ci);
            room.Table.Add(new Slot(card, null));
            room.StatusText = $"{room.Players[pIdx].Name}: {RankName(card.Rank)}";
            room.Version++;
            room.UpdatedAt = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds();
            bool resolved = room.Taking && CheckAutoFinishBout(room);
            MaybeScheduleBot(room, resolved ? 1150 : 750);
            return null;
        }

        if (action == "transfer")
        {
            string cid = OptString(data, "card_id");
            int ci = FindCardIdx(hand, cid);
            if (ci < 0) return "Карта не найдена";
            var card = hand[ci];
            if (!CanTransferCard(room, pIdx, card)) return "Нельзя перевести эту карту";
            hand.RemoveAt(ci);
            room.Table.Add(new Slot(card, null));
            (room.Attacker, room.Defender) = (room.Defender, room.Attacker);
            room.StatusText = $"{room.Players[pIdx].Name} перевёл(а)!";
            room.Version++;
            room.UpdatedAt = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds();
            MaybeScheduleBot(room);
            return null;
        }

        if (action == "defend")
        {
            if (pIdx != room.Defender || room.Taking) return "Сейчас не ваша защита";
            string cid = OptString(data, "card_id");
            int ci = FindCardIdx(hand, cid);
            if (ci < 0) return "Карта не найдена";
            var card = hand[ci];
            int slotIdx = OptInt(data, "slot_idx", -1);
            if (slotIdx < 0)
            {
                for (int i = 0; i < room.Table.Count; i++)
                {
                    var s = room.Table[i];
                    if (s.Defense is null && CanBeat(s.Attack, card, room.TrumpSuit))
                    {
                        slotIdx = i;
                        break;
                    }
                }
            }
            if (slotIdx < 0 || slotIdx >= room.Table.Count) return "Нечего бить этой картой";
            var slot = room.Table[slotIdx];
            if (slot.Defense is not null) return "Эта карта уже побита";
            if (!CanBeat(slot.Attack, card, room.TrumpSuit)) return "Эта карта слабее";
            hand.RemoveAt(ci);
            slot.Defense = card;
            room.Version++;
            room.UpdatedAt = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds();
            bool resolved = CheckAutoFinishBout(room);
            MaybeScheduleBot(room, resolved ? 1150 : 750);
            return null;
        }

        if (action == "take")
        {
            if (pIdx != room.Defender || room.Taking || UnbeatenCount(room) == 0) return "Сейчас нельзя взять";
            room.Taking = true;
            room.StatusText = $"{room.Players[pIdx].Name} берёт карты";
            room.Version++;
            room.UpdatedAt = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds();
            bool resolved = CheckAutoFinishBout(room);
            MaybeScheduleBot(room, resolved ? 1150 : 750);
            return null;
        }

        if (action == "pass")
        {
            if (pIdx != room.Attacker || room.Table.Count == 0) return "Сейчас нельзя завершить ход";
            if (room.Taking)
            {
                ResolveBout(room, true, true);
                MaybeScheduleBot(room, 1150);
                return null;
            }
            if (UnbeatenCount(room) == 0)
            {
                ResolveBout(room, false, true);
                MaybeScheduleBot(room, 1150);
                return null;
            }
            return "Не все карты побиты";
        }

        return "Неизвестное действие";
    }

    private static JsonObject GetPublicState(Room room, int pIdx)
    {
        int opp = 1 - pIdx;
        var me = room.Players[pIdx];
        var oppPlayer = opp < room.Players.Count ? room.Players[opp] : null;
        bool playing = room.Phase != "waiting";

        var myHandArr = new JsonArray();
        if (playing)
            foreach (var c in room.Hand(pIdx)) myHandArr.Add(c.ToJson());

        var tableArr = new JsonArray();
        foreach (var s in room.Table) tableArr.Add(s.ToJson());

        JsonNode? winnerNode = room.Winner switch
        {
            int wi => JsonValue.Create(wi),
            string ws => JsonValue.Create(ws),
            _ => null
        };

        return new JsonObject
        {
            ["code"] = room.Code,
            ["version"] = room.Version,
            ["mode"] = room.Mode,
            ["deck_size"] = room.DeckSize,
            ["vs_bot"] = room.VsBot,
            ["phase"] = room.Phase,
            ["my_idx"] = pIdx,
            ["my_name"] = me.Name,
            ["opp_name"] = oppPlayer?.Name,
            ["opp_hand_count"] = playing ? room.Hand(opp).Count : 0,
            ["my_hand"] = myHandArr,
            ["deck_count"] = playing ? room.Deck.Count : 0,
            ["trump_card"] = (playing && room.Deck.Count > 0 && room.TrumpCard is not null) ? room.TrumpCard.ToJson() : null,
            ["trump_suit"] = room.TrumpSuit,
            ["discard_count"] = room.DiscardCount,
            ["table"] = tableArr,
            ["attacker"] = room.Attacker,
            ["defender"] = room.Defender,
            ["taking"] = room.Taking,
            ["max_attack"] = playing ? MaxAttack(room) : 5,
            ["winner"] = winnerNode,
            ["loser"] = room.Loser.HasValue ? JsonValue.Create(room.Loser.Value) : null,
            ["rematch_voted"] = room.RematchVotes.Contains(pIdx),
            ["rematch_count"] = room.RematchVotes.Count,
            ["status_text"] = room.StatusText,
            ["last_bout"] = room.LastBout?.ToJson()
        };
    }

    public int CountWaitingRooms()
    {
        lock (_lock)
        {
            PruneRooms();
            return _rooms.Values.Count(r => r.Phase == "waiting" && !r.VsBot && r.Players.Count > 0);
        }
    }

    public ApiResult ListRooms()
    {
        lock (_lock)
        {
            PruneRooms();
            var arr = new JsonArray();
            foreach (var r in _rooms.Values
                         .Where(x => x.Phase == "waiting" && !x.VsBot && x.Players.Count > 0)
                         .OrderBy(x => x.Code, StringComparer.Ordinal))
            {
                arr.Add(new JsonObject
                {
                    ["code"] = r.Code,
                    ["host_name"] = r.Players[0].Name,
                    ["mode"] = r.Mode,
                    ["deck_size"] = r.DeckSize
                });
            }
            return new ApiResult(200, new JsonObject { ["rooms"] = arr });
        }
    }

    public ApiResult CreateRoom(JsonObject data)
    {
        lock (_lock)
        {
            PruneRooms();
            string name = OptString(data, "name").Trim();
            if (name.Length == 0) name = "Игрок 1";
            if (name.Length > 16) name = name[..16];
            string mode = OptString(data, "mode", "podkidnoy");
            if (mode != "perevodnoy") mode = "podkidnoy";
            int deckSize = OptInt(data, "deck_size", 36) == 24 ? 24 : 36;
            bool vsBot = OptBool(data, "vs_bot", false);

            string token = MakeToken();
            var room = new Room
            {
                Code = MakeRoomCode(),
                Mode = mode,
                DeckSize = deckSize,
                VsBot = vsBot,
                UpdatedAt = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds()
            };
            room.Players.Add(new Player(name, token));

            if (vsBot)
            {
                room.Players.Add(new Player("Бот", "__BOT__"));
                SetupGame(room, null);
                MaybeScheduleBot(room);
            }
            _rooms[room.Code] = room;

            return new ApiResult(200, new JsonObject
            {
                ["code"] = room.Code,
                ["token"] = token,
                ["state"] = GetPublicState(room, 0)
            });
        }
    }

    public ApiResult JoinRoom(JsonObject data)
    {
        lock (_lock)
        {
            string code = OptString(data, "code").Trim();
            string name = OptString(data, "name").Trim();
            if (name.Length == 0) name = "Игрок 2";
            if (name.Length > 16) name = name[..16];

            if (!_rooms.TryGetValue(code, out var room))
                return new ApiResult(404, ErrObj("Комната не найдена"));
            if (room.Phase != "waiting" || room.Players.Count >= 2)
                return new ApiResult(409, ErrObj("Комната уже заполнена"));

            string token = MakeToken();
            room.Players.Add(new Player(name, token));
            SetupGame(room, null);

            return new ApiResult(200, new JsonObject
            {
                ["code"] = room.Code,
                ["token"] = token,
                ["state"] = GetPublicState(room, 1)
            });
        }
    }

    public ApiResult GetState(string code, string token, int clientVersion)
    {
        lock (_lock)
        {
            if (!_rooms.TryGetValue(code, out var room))
                return new ApiResult(404, ErrObj("Комната не найдена"));
            int pIdx = GetPlayerIdx(room, token);
            if (pIdx < 0) return new ApiResult(403, ErrObj("Игрок не найден"));
            if (room.Version == clientVersion)
            {
                return new ApiResult(200, new JsonObject
                {
                    ["unchanged"] = true,
                    ["version"] = room.Version
                });
            }
            return new ApiResult(200, new JsonObject
            {
                ["unchanged"] = false,
                ["state"] = GetPublicState(room, pIdx)
            });
        }
    }

    public ApiResult ApplyAction(JsonObject data)
    {
        lock (_lock)
        {
            string code = OptString(data, "code").Trim();
            string token = OptString(data, "token").Trim();
            if (!_rooms.TryGetValue(code, out var room))
                return new ApiResult(404, ErrObj("Комната не найдена"));
            int pIdx = GetPlayerIdx(room, token);
            if (pIdx < 0) return new ApiResult(403, ErrObj("Игрок не найден"));
            string? err = ApplyActionLocked(room, pIdx, data);
            if (err is not null) return new ApiResult(400, ErrObj(err));
            return new ApiResult(200, new JsonObject
            {
                ["ok"] = true,
                ["state"] = GetPublicState(room, pIdx)
            });
        }
    }

    public ApiResult LeaveRoom(JsonObject data)
    {
        lock (_lock)
        {
            string code = OptString(data, "code").Trim();
            string token = OptString(data, "token").Trim();
            if (_rooms.TryGetValue(code, out var room) && GetPlayerIdx(room, token) >= 0)
                _rooms.Remove(code);
            return new ApiResult(200, new JsonObject { ["ok"] = true });
        }
    }
}
