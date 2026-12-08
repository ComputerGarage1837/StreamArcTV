using System.Text.Json;
using System.Text.Json.Serialization;

namespace StreamArcTV.Data;

public class LoginResponse
{
    [JsonPropertyName("user_info")] public UserInfo? UserInfo { get; set; }
    [JsonPropertyName("server_info")] public ServerInfo? ServerInfo { get; set; }
}

public class UserInfo
{
    [JsonPropertyName("username")] public JsonElement? Username { get; set; }
    [JsonPropertyName("password")] public JsonElement? Password { get; set; }
    [JsonPropertyName("message")] public JsonElement? Message { get; set; }
    [JsonPropertyName("auth")] public JsonElement? Auth { get; set; }
    [JsonPropertyName("status")] public JsonElement? Status { get; set; }
    [JsonPropertyName("exp_date")] public JsonElement? ExpDate { get; set; }
    [JsonPropertyName("is_trial")] public JsonElement? IsTrial { get; set; }
    [JsonPropertyName("active_cons")] public JsonElement? ActiveCons { get; set; }
    [JsonPropertyName("created_at")] public JsonElement? CreatedAt { get; set; }
    [JsonPropertyName("max_connections")] public JsonElement? MaxConnections { get; set; }

    public bool IsAuthenticated
    {
        get
        {
            if (Auth == null) return false;
            if (Auth.Value.ValueKind == JsonValueKind.True) return true;
            if (Auth.Value.ValueKind is JsonValueKind.False or JsonValueKind.Undefined or JsonValueKind.Null) return false;
            var s = Auth.Str();
            return s == "1" || string.Equals(s, "true", StringComparison.OrdinalIgnoreCase);
        }
    }

    public long? ExpDateEpochSeconds => Json.PositiveLong(ExpDate.Str());

    public Account ToAccount(string username, string password) => new(
        username, password,
        Status.Str(),
        ExpDateEpochSeconds,
        MaxConnections.Str(),
        ActiveCons.Str(),
        Json.PositiveLong(CreatedAt.Str()),
        IsTrial.Str() == "1" || string.Equals(IsTrial.Str(), "true", StringComparison.OrdinalIgnoreCase));
}

public class ServerInfo
{
    [JsonPropertyName("url")] public JsonElement? Url { get; set; }
    [JsonPropertyName("port")] public JsonElement? Port { get; set; }
    [JsonPropertyName("https_port")] public JsonElement? HttpsPort { get; set; }
    [JsonPropertyName("server_protocol")] public JsonElement? ServerProtocol { get; set; }
}

public class Category
{
    [JsonPropertyName("category_id")] public JsonElement? IdRaw { get; set; }
    [JsonPropertyName("category_name")] public JsonElement? NameRaw { get; set; }

    [JsonIgnore] public string? Id { get => _id ?? IdRaw.Str(); set => _id = value; }
    [JsonIgnore] public string? Name { get => _name ?? NameRaw.Str(); set => _name = value; }
    private string? _id, _name;
    private bool _idSet;

    public Category() { }

    public Category(string? id, string? name)
    {
        _id = id; _idSet = true; _name = name;
        IdRaw = null; NameRaw = null;
    }

    /// Distinguishes the synthetic "All" category (null id) from a category whose id is missing.
    [JsonIgnore] public bool HasExplicitNullId => _idSet && _id == null;
}

/// Extra facts about a movie or show from the provider (get_vod_info / get_series_info).
public record Details(string? Plot, string? Cast, string? Director, string? Genre, string? Year, string? Rating,
    string? Duration, string? Trailer, string? Backdrop, string? Poster)
{
    /// A watchable address for the trailer: the provider usually sends a YouTube id.
    public string? TrailerUrl => string.IsNullOrWhiteSpace(Trailer) ? null
        : Trailer!.Trim().StartsWith("http", StringComparison.OrdinalIgnoreCase) ? Trailer.Trim() : $"https://www.youtube.com/watch?v={Trailer.Trim()}";
}

/// A show's details together with its episodes.
public record SeriesData(Details? Details, List<Episode> Episodes);

public class Stream
{
    [JsonPropertyName("name")] public JsonElement? NameRaw { get; set; }
    [JsonPropertyName("stream_id")] public JsonElement? StreamIdRaw { get; set; }
    [JsonPropertyName("series_id")] public JsonElement? SeriesIdRaw { get; set; }
    [JsonPropertyName("stream_icon")] public JsonElement? IconRaw { get; set; }
    [JsonPropertyName("cover")] public JsonElement? CoverRaw { get; set; }
    [JsonPropertyName("plot")] public JsonElement? PlotRaw { get; set; }
    [JsonPropertyName("genre")] public JsonElement? GenreRaw { get; set; }
    [JsonPropertyName("category_id")] public JsonElement? CategoryIdRaw { get; set; }
    [JsonPropertyName("category_ids")] public JsonElement? CategoryIdsRaw { get; set; }
    [JsonPropertyName("container_extension")] public JsonElement? ContainerExtensionRaw { get; set; }
    [JsonPropertyName("epg_channel_id")] public JsonElement? EpgChannelIdRaw { get; set; }
    [JsonPropertyName("num")] public JsonElement? NumberRaw { get; set; }
    [JsonPropertyName("rating")] public JsonElement? RatingRaw { get; set; }
    [JsonPropertyName("added")] public JsonElement? AddedRaw { get; set; }
    [JsonPropertyName("year")] public JsonElement? YearRaw { get; set; }
    // Names are matched without regard to case (see Json.Options), so "releaseDate" also reads panels that send
    // "releasedate". A second property spelled "releasedate" collided with it and stopped every list from loading.
    [JsonPropertyName("releaseDate")] public JsonElement? ReleaseDateRaw { get; set; }
    [JsonPropertyName("release_date")] public JsonElement? ReleaseDateRaw2 { get; set; }

    // The raw JSON is parsed once per field and remembered: these are read thousands of times while filtering.
    private string? _name, _streamId, _seriesId, _icon, _cover, _genre, _categoryId, _added;
    private bool _nameSet, _streamIdSet, _seriesIdSet, _iconSet, _coverSet, _genreSet, _categoryIdSet, _addedSet;
    private List<string>? _genres, _allCategoryIds;
    private long? _addedEpoch;

    [JsonIgnore] public string? Name { get { if (!_nameSet) { _name = NameRaw.Str(); _nameSet = true; } return _name; } }
    [JsonIgnore] public string? StreamId { get { if (!_streamIdSet) { _streamId = StreamIdRaw.Str(); _streamIdSet = true; } return _streamId; } }
    [JsonIgnore] public string? SeriesId { get { if (!_seriesIdSet) { _seriesId = SeriesIdRaw.Str(); _seriesIdSet = true; } return _seriesId; } }
    [JsonIgnore] public string? Icon { get { if (!_iconSet) { _icon = IconRaw.Str(); _iconSet = true; } return _icon; } }
    [JsonIgnore] public string? Cover { get { if (!_coverSet) { _cover = CoverRaw.Str(); _coverSet = true; } return _cover; } }
    [JsonIgnore] public string? Plot => PlotRaw.Str();
    [JsonIgnore] public string? Genre { get { if (!_genreSet) { _genre = GenreRaw.Str(); _genreSet = true; } return _genre; } }
    [JsonIgnore] public string? CategoryId { get { if (!_categoryIdSet) { _categoryId = CategoryIdRaw.Str(); _categoryIdSet = true; } return _categoryId; } }
    [JsonIgnore] public string? ContainerExtension => ContainerExtensionRaw.Str();
    [JsonIgnore] public string? EpgChannelId => EpgChannelIdRaw.Str();
    [JsonIgnore] public string? Number => NumberRaw.Str();
    [JsonIgnore] public string? Rating => RatingRaw.Str();
    [JsonIgnore] public string? Added { get { if (!_addedSet) { _added = AddedRaw.Str(); _addedSet = true; } return _added; } }

    private int? _releaseMonths;
    private bool _releaseSet;

    /// Release month as year * 12 + month (a year alone counts as mid-year), or null when the title has no date.
    /// Read from the panel's release date, its year field, or a "(2025)" at the end of the name.
    [JsonIgnore]
    public int? ReleaseMonths
    {
        get
        {
            if (_releaseSet) return _releaseMonths;
            _releaseSet = true;
            static int? FromDate(string? d)
            {
                var t = d?.Trim();
                if (t == null || t.Length < 4) return null;
                int y; int? m = null;
                if (char.IsDigit(t[0]) && char.IsDigit(t[1]) && char.IsDigit(t[2]) && char.IsDigit(t[3]))
                {
                    y = int.Parse(t[..4]);
                    if (t.Length >= 7 && (t[4] == '-' || t[4] == '/') && int.TryParse(t.AsSpan(5, 2), out var mm)) m = mm;
                }
                else if (t.Length >= 10 && char.IsDigit(t[6]) && char.IsDigit(t[9]) && int.TryParse(t.AsSpan(6, 4), out y))
                {
                    if (int.TryParse(t.AsSpan(3, 2), out var mm)) m = mm;
                }
                else return null;
                if (y < 1900 || y > 2100) return null;
                return y * 12 + (m is >= 1 and <= 12 ? m.Value : 6);
            }
            _releaseMonths = FromDate(ReleaseDateRaw.Str()) ?? FromDate(ReleaseDateRaw2.Str()) ?? FromDate(YearRaw.Str());
            if (_releaseMonths == null)
            {
                var n = Name;
                var open = n?.LastIndexOf('(') ?? -1;
                if (n != null && open >= 0 && n.Length >= open + 6 && n[open + 5] == ')' && int.TryParse(n.AsSpan(open + 1, 4), out var y) && y is >= 1900 and <= 2100)
                    _releaseMonths = y * 12 + 6;
            }
            return _releaseMonths;
        }
    }

    /// The panel's "added" timestamp as a number (0 when missing), for sorting.
    [JsonIgnore] public long AddedEpoch => _addedEpoch ??= long.TryParse(Added?.Trim(), out var a) ? a : 0L;

    [JsonIgnore]
    public List<string> CategoryIds
    {
        get
        {
            if (CategoryIdsRaw == null || CategoryIdsRaw.Value.ValueKind != JsonValueKind.Array) return new();
            return CategoryIdsRaw.Value.EnumerateArray().Select(e => e.Str()).Where(s => s != null).Select(s => s!).ToList();
        }
    }

    /// Genre names from the panel's free-text genre field ("Comedy, Drama" → [Comedy, Drama]).
    [JsonIgnore]
    public List<string> Genres => _genres ??=
        (Genre ?? "").Split(new[] { ',', '/', '|', ';' }).Select(s => s.Trim())
            .Where(s => s.Length >= 2 && s.Length <= 30).Distinct().ToList();

    /// Every category this item belongs to (some panels send a list as well as the single id).
    [JsonIgnore]
    public List<string> AllCategoryIds
    {
        get
        {
            if (_allCategoryIds != null) return _allCategoryIds;
            var l = new List<string>();
            if (CategoryId != null) l.Add(CategoryId);
            l.AddRange(CategoryIds);
            return _allCategoryIds = l.Select(s => s.Trim()).Where(s => s.Length > 0).Distinct().ToList();
        }
    }

    /// Stream id for live/movies, series id for series.
    [JsonIgnore] public string? Id => StreamId ?? SeriesId;

    [JsonIgnore]
    public string? Image =>
        !string.IsNullOrWhiteSpace(Icon) ? Icon : (!string.IsNullOrWhiteSpace(Cover) ? Cover : null);
}

/// One episode of a series, as returned by `get_series_info`.
public record Episode(string Id, string Title, int Season, int Number, string ContainerExtension, string? Plot, string? Duration);

/// Locally stored, signed-in account for one service.
public record Account(
    string Username,
    string Password,
    string? Status,
    long? ExpDate,           // epoch seconds, null = unlimited/unknown
    string? MaxConnections,
    string? ActiveConnections,
    long? CreatedAt,
    bool IsTrial);

/// JSON helpers: Xtream panels send numbers as strings and strings as numbers interchangeably.
public static class Json
{
    public static readonly JsonSerializerOptions Options = new()
    {
        PropertyNameCaseInsensitive = true,
        NumberHandling = JsonNumberHandling.AllowReadingFromString,
        ReadCommentHandling = JsonCommentHandling.Skip,
        AllowTrailingCommas = true,
        DefaultIgnoreCondition = JsonIgnoreCondition.WhenWritingNull,
    };

    public static string? Str(this JsonElement? e) => e == null ? null : e.Value.Str();

    public static string? Str(this JsonElement e) => e.ValueKind switch
    {
        JsonValueKind.String => e.GetString(),
        JsonValueKind.Number => e.GetRawText(),
        JsonValueKind.True => "true",
        JsonValueKind.False => "false",
        _ => null
    };

    public static long? PositiveLong(string? s) =>
        long.TryParse(s?.Trim(), out var v) && v > 0 ? v : null;

    public static JsonElement? Get(this JsonElement o, string name) =>
        o.ValueKind == JsonValueKind.Object && o.TryGetProperty(name, out var v) && v.ValueKind != JsonValueKind.Null ? v : null;
}
