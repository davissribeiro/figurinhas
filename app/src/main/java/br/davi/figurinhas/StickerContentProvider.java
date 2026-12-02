package br.davi.figurinhas;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.content.UriMatcher;
import android.content.res.AssetFileDescriptor;
import android.database.Cursor;
import android.database.MatrixCursor;
import android.net.Uri;
import android.os.ParcelFileDescriptor;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileNotFoundException;
import java.util.Collections;
import java.util.List;

/** Contrato do WhatsApp para apps de figurinhas de terceiros. A pasta "soltas" nunca é exposta. */
public class StickerContentProvider extends ContentProvider {

    private static final String[] PACK_COLS = {
            "sticker_pack_identifier", "sticker_pack_name", "sticker_pack_publisher", "sticker_pack_icon",
            "android_play_store_link", "ios_app_download_link", "sticker_pack_publisher_email",
            "sticker_pack_publisher_website", "sticker_pack_privacy_policy_website",
            "sticker_pack_license_agreement_website", "image_data_version",
            "whatsapp_will_not_cache_stickers", "animated_sticker_pack"
    };
    private static final String[] STICKER_COLS = {"sticker_file_name", "sticker_emoji", "sticker_accessibility_text"};

    private static final int METADATA_ALL = 1, METADATA_ONE = 2, STICKERS = 3, ASSET = 4;
    private UriMatcher matcher;
    private String authority;

    @Override
    public boolean onCreate() {
        authority = getContext().getPackageName() + ".stickercontentprovider";
        matcher = new UriMatcher(UriMatcher.NO_MATCH);
        matcher.addURI(authority, "metadata", METADATA_ALL);
        matcher.addURI(authority, "metadata/*", METADATA_ONE);
        matcher.addURI(authority, "stickers/*", STICKERS);
        matcher.addURI(authority, "stickers_asset/*/*", ASSET);
        return true;
    }

    private JSONObject exposto(String id) {
        if (PackStore.LOOSE.equals(id)) return null;
        return PackStore.read(getContext(), id);
    }

    @Override
    public Cursor query(Uri uri, String[] projection, String selection, String[] args, String sort) {
        int m = matcher.match(uri);
        if (m == METADATA_ALL) return packCursor(uri, PackStore.all(getContext(), false));
        if (m == METADATA_ONE) {
            JSONObject p = exposto(uri.getLastPathSegment());
            return packCursor(uri, p == null ? Collections.emptyList() : Collections.singletonList(p));
        }
        if (m == STICKERS) {
            MatrixCursor c = new MatrixCursor(STICKER_COLS);
            JSONObject p = exposto(uri.getLastPathSegment());
            if (p != null) {
                JSONArray st = p.optJSONArray("stickers");
                for (int i = 0; st != null && i < st.length(); i++) {
                    JSONObject s = st.optJSONObject(i);
                    if (!s.optBoolean("valid", true)) continue;
                    c.addRow(new Object[]{s.optString("file"), s.optString("emoji", "😀"), "Figurinha"});
                }
            }
            c.setNotificationUri(getContext().getContentResolver(), uri);
            return c;
        }
        throw new IllegalArgumentException("URI desconhecida: " + uri);
    }

    private Cursor packCursor(Uri uri, List<JSONObject> packs) {
        MatrixCursor c = new MatrixCursor(PACK_COLS);
        for (JSONObject p : packs) {
            c.addRow(new Object[]{
                    p.optString("id"), p.optString("name"), p.optString("publisher"), PackStore.TRAY,
                    "", "", "", "", "", "",
                    String.valueOf(p.optInt("version", 1)), 0, p.optBoolean("animated") ? 1 : 0
            });
        }
        c.setNotificationUri(getContext().getContentResolver(), uri);
        return c;
    }

    @Override
    public AssetFileDescriptor openAssetFile(Uri uri, String mode) throws FileNotFoundException {
        if (matcher.match(uri) != ASSET) throw new FileNotFoundException(uri.toString());
        List<String> seg = uri.getPathSegments();
        String id = seg.get(seg.size() - 2), name = seg.get(seg.size() - 1);
        if (PackStore.LOOSE.equals(id) || name.contains("/") || name.contains("..")) throw new FileNotFoundException(name);
        File f = new File(PackStore.dir(getContext(), id), name);
        if (!f.exists()) throw new FileNotFoundException(f.getName());
        ParcelFileDescriptor pfd = ParcelFileDescriptor.open(f, ParcelFileDescriptor.MODE_READ_ONLY);
        return new AssetFileDescriptor(pfd, 0, AssetFileDescriptor.UNKNOWN_LENGTH);
    }

    @Override
    public String getType(Uri uri) {
        switch (matcher.match(uri)) {
            case METADATA_ALL: return "vnd.android.cursor.dir/vnd." + authority + ".metadata";
            case METADATA_ONE: return "vnd.android.cursor.item/vnd." + authority + ".metadata";
            case STICKERS: return "vnd.android.cursor.dir/vnd." + authority + ".stickers";
            case ASSET: return uri.getLastPathSegment().endsWith(".png") ? "image/png" : "image/webp";
            default: throw new IllegalArgumentException("URI desconhecida: " + uri);
        }
    }

    @Override public Uri insert(Uri uri, ContentValues v) { throw new UnsupportedOperationException(); }
    @Override public int delete(Uri uri, String s, String[] a) { throw new UnsupportedOperationException(); }
    @Override public int update(Uri uri, ContentValues v, String s, String[] a) { throw new UnsupportedOperationException(); }
}
