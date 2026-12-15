package top.niunaijun.blackbox.media;

import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.database.MatrixCursor;
import android.database.sqlite.SQLiteDatabase;
import android.graphics.BitmapFactory;
import android.media.MediaMetadataRetriever;
import android.net.Uri;
import android.os.ParcelFileDescriptor;
import android.provider.MediaStore;
import android.text.TextUtils;
import android.webkit.MimeTypeMap;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.zip.CRC32;

import top.niunaijun.blackbox.BlackBoxCore;
import top.niunaijun.blackbox.core.env.BEnvironment;
import top.niunaijun.blackbox.utils.BzFileUtils;
import top.niunaijun.blackbox.utils.Slog;

public final class BlackBoxMediaStore {
    private static final String TAG = "BlackBoxMediaStore";
    private static final String DATABASE_NAME = "media-index.db";
    private static final int DATABASE_VERSION = 2;

    private static final Object DB_LOCK = new Object();
    private static SQLiteDatabase sDatabase;

    private BlackBoxMediaStore() {
    }

    public static File getImagesRoot(int userId) {
        return new File(BEnvironment.getExternalUserDir(userId), BlackBoxMediaContract.ROOT_IMAGES);
    }

    public static File getVideosRoot(int userId) {
        return new File(BEnvironment.getExternalUserDir(userId), BlackBoxMediaContract.ROOT_VIDEOS);
    }

    public static List<BlackBoxMediaEntry> listMediaEntries(int userId) {
        ensureFresh(userId, MediaStore.Files.FileColumns.MEDIA_TYPE_NONE);
        synchronized (DB_LOCK) {
            return queryEntriesLocked(getDatabaseLocked(),
                    BlackBoxMediaContract.COL_USER_ID + "=?",
                    new String[]{String.valueOf(userId)},
                    BlackBoxMediaContract.COL_DATE_MODIFIED + " DESC, " + BlackBoxMediaContract.COL_ID + " DESC");
        }
    }

    public static BlackBoxMediaEntry getEntry(int userId, long id) {
        ensureFresh(userId, MediaStore.Files.FileColumns.MEDIA_TYPE_NONE);
        synchronized (DB_LOCK) {
            List<BlackBoxMediaEntry> entries = queryEntriesLocked(
                    getDatabaseLocked(),
                    BlackBoxMediaContract.COL_USER_ID + "=? AND " + BlackBoxMediaContract.COL_ID + "=?",
                    new String[]{String.valueOf(userId), String.valueOf(id)},
                    null
            );
            return entries.isEmpty() ? null : entries.get(0);
        }
    }

    public static BlackBoxMediaEntry importMedia(Context context, int userId, Uri sourceUri, String mimeHint) throws IOException {
        if (sourceUri == null) {
            throw new IOException("Missing source URI");
        }
        ensureRoots(userId);
        String resolvedMime = context.getContentResolver().getType(sourceUri);
        if (TextUtils.isEmpty(resolvedMime)) {
            resolvedMime = mimeHint;
        }
        String displayName = queryDisplayName(context, sourceUri);
        if (TextUtils.isEmpty(displayName)) {
            displayName = "shared_" + System.currentTimeMillis();
        }
        if (TextUtils.isEmpty(resolvedMime) || isGenericMimeType(resolvedMime)) {
            resolvedMime = guessMimeFromName(displayName);
        }
        int mediaType = BlackBoxMediaContract.mediaTypeForMime(resolvedMime);
        if (mediaType == MediaStore.Files.FileColumns.MEDIA_TYPE_NONE) {
            throw new IOException("Only images and videos are supported");
        }

        File targetDir = mediaType == MediaStore.Files.FileColumns.MEDIA_TYPE_VIDEO
                ? getVideosRoot(userId)
                : getImagesRoot(userId);
        if (!targetDir.exists()) {
            BzFileUtils.mkdirs(targetDir);
        }
        if (!isSafeMediaPath(userId, mediaType, targetDir, true)) {
            throw new IOException("Media target directory is outside the virtual gallery");
        }

        String safeName = buildSafeDisplayName(displayName, resolvedMime, mediaType);
        File target = createUniqueMediaFile(userId, targetDir, safeName, mediaType);
        try {
            InputStream inputStream = context.getContentResolver().openInputStream(sourceUri);
            if (inputStream == null) {
                throw new IOException("Unable to open source URI");
            }
            BzFileUtils.copyFileOrThrow(inputStream, target);
        } catch (IOException error) {
            target.delete();
            throw error;
        } catch (RuntimeException error) {
            target.delete();
            throw new IOException("Unable to copy source media", error);
        }
        BlackBoxMediaEntry entry;
        try {
            entry = upsertFile(userId, target, mediaType, resolvedMime);
        } catch (RuntimeException error) {
            target.delete();
            throw new IOException("Failed to index imported media", error);
        }
        invalidateStoredState(userId, entry.getMediaType());
        return entry;
    }

    public static void rescanUser(int userId) {
        ensureRoots(userId);
        synchronized (DB_LOCK) {
            SQLiteDatabase database = getDatabaseLocked();
            scanRootLocked(database, userId, MediaStore.Files.FileColumns.MEDIA_TYPE_IMAGE, getImagesRoot(userId));
            scanRootLocked(database, userId, MediaStore.Files.FileColumns.MEDIA_TYPE_VIDEO, getVideosRoot(userId));
        }
    }

    public static Cursor query(int userId, Uri uri, String[] projection, String selection, String[] selectionArgs, String sortOrder) {
        if (!isSafeSelection(selection)) {
            return buildCompatCursor(projection, null);
        }
        int mediaType = resolveMediaType(uri);
        ensureFresh(userId, mediaType);
        synchronized (DB_LOCK) {
            SQLiteDatabase database = getDatabaseLocked();
            String finalSelection = buildSelection(uri, userId, mediaType, selection);
            String orderBy = normalizeSortOrder(sortOrder);
            try {
                List<BlackBoxMediaEntry> entries = queryEntriesLocked(database, finalSelection, selectionArgs, orderBy);
                return buildCompatCursor(projection, entries);
            } catch (RuntimeException error) {
                Slog.w(TAG, "Media query failed: " + error.getMessage());
                return buildCompatCursor(projection, null);
            }
        }
    }

    private static Cursor buildCompatCursor(String[] projection, List<BlackBoxMediaEntry> entries) {
        String[] columns = compatProjection(projection);
        MatrixCursor cursor = new MatrixCursor(columns);
        if (entries == null) {
            return cursor;
        }
        for (BlackBoxMediaEntry entry : entries) {
            Object[] row = new Object[columns.length];
            for (int i = 0; i < columns.length; i++) {
                row[i] = valueForColumn(entry, columns[i]);
            }
            cursor.addRow(row);
        }
        return cursor;
    }

    private static String[] compatProjection(String[] projection) {
        if (projection == null || projection.length == 0) {
            return defaultProjection();
        }
        String[] columns = projection.clone();
        for (int i = 0; i < columns.length; i++) {
            if (columns[i] == null) {
                columns[i] = "";
            }
        }
        return columns;
    }

    private static String[] defaultProjection() {
        return new String[]{
                BlackBoxMediaContract.COL_ID,
                BlackBoxMediaContract.COL_MEDIA_TYPE,
                BlackBoxMediaContract.COL_DISPLAY_NAME,
                BlackBoxMediaContract.COL_TITLE,
                BlackBoxMediaContract.COL_MIME_TYPE,
                BlackBoxMediaContract.COL_SIZE,
                BlackBoxMediaContract.COL_DATE_ADDED,
                BlackBoxMediaContract.COL_DATE_MODIFIED,
                BlackBoxMediaContract.COL_DATE_TAKEN,
                BlackBoxMediaContract.COL_RELATIVE_PATH,
                BlackBoxMediaContract.COL_BUCKET_DISPLAY_NAME,
                BlackBoxMediaContract.COL_BUCKET_ID,
                BlackBoxMediaContract.COL_WIDTH,
                BlackBoxMediaContract.COL_HEIGHT,
                BlackBoxMediaContract.COL_DURATION,
                BlackBoxMediaContract.COL_IS_PENDING,
                BlackBoxMediaContract.COL_DATA,
                "orientation",
                "is_favorite",
                "is_trashed",
                "volume_name",
                "owner_package_name"
        };
    }

    private static Object valueForColumn(BlackBoxMediaEntry entry, String column) {
        if (entry == null || column == null) return null;
        switch (column) {
            case BlackBoxMediaContract.COL_ID:
                return entry.getId();
            case BlackBoxMediaContract.COL_MEDIA_TYPE:
                return entry.getMediaType();
            case BlackBoxMediaContract.COL_DISPLAY_NAME:
                return buildSafeDisplayName(entry.getDisplayName(), entry.getMimeType(), entry.getMediaType());
            case BlackBoxMediaContract.COL_TITLE:
                return entry.getTitle();
            case BlackBoxMediaContract.COL_MIME_TYPE:
                return entry.getMimeType();
            case BlackBoxMediaContract.COL_SIZE:
                return entry.getSize();
            case BlackBoxMediaContract.COL_DATE_ADDED:
                return entry.getDateAdded();
            case BlackBoxMediaContract.COL_DATE_MODIFIED:
                return entry.getDateModified();
            case BlackBoxMediaContract.COL_DATE_TAKEN:
                return entry.getDateTaken();
            case BlackBoxMediaContract.COL_RELATIVE_PATH:
                return normalizeRelativePath(entry.getRelativePath(), entry.getMediaType());
            case BlackBoxMediaContract.COL_BUCKET_DISPLAY_NAME:
                return entry.getBucketDisplayName();
            case BlackBoxMediaContract.COL_BUCKET_ID:
                return entry.getBucketId();
            case BlackBoxMediaContract.COL_WIDTH:
                return entry.getWidth();
            case BlackBoxMediaContract.COL_HEIGHT:
                return entry.getHeight();
            case BlackBoxMediaContract.COL_DURATION:
                return entry.getDuration();
            case BlackBoxMediaContract.COL_IS_PENDING:
                return entry.getIsPending();
            case BlackBoxMediaContract.COL_DATA:
                return buildVirtualDataPath(entry);
            case "orientation":
            case "is_favorite":
            case "is_trashed":
                return 0;
            case "volume_name":
                return BlackBoxMediaContract.EXTERNAL_VOLUME;
            case "owner_package_name":
                return "";
            default:
                return null;
        }
    }

    public static Uri insert(int userId, Uri uri, ContentValues values) throws IOException {
        int mediaType = resolveMediaType(uri);
        Integer requestedMediaType = values.getAsInteger(BlackBoxMediaContract.COL_MEDIA_TYPE);
        if (isSupportedMediaType(mediaType) && requestedMediaType != null && requestedMediaType != mediaType) {
            throw new IOException("Media type does not match collection URI");
        }
        if (mediaType == MediaStore.Files.FileColumns.MEDIA_TYPE_NONE) {
            mediaType = requestedMediaType != null
                    ? requestedMediaType
                    : BlackBoxMediaContract.mediaTypeForMime(values.getAsString(BlackBoxMediaContract.COL_MIME_TYPE));
        }
        if (!isSupportedMediaType(mediaType)) {
            throw new IOException("Unsupported media type");
        }
        ensureRoots(userId);

        String displayName = values.getAsString(BlackBoxMediaContract.COL_DISPLAY_NAME);
        if (TextUtils.isEmpty(displayName)) {
            displayName = "media_" + System.currentTimeMillis();
        }
        String mimeType = values.getAsString(BlackBoxMediaContract.COL_MIME_TYPE);
        if (TextUtils.isEmpty(mimeType)) {
            mimeType = guessMimeFromName(displayName);
        }
        if (TextUtils.isEmpty(mimeType)) {
            mimeType = mediaType == MediaStore.Files.FileColumns.MEDIA_TYPE_VIDEO ? "video/mp4" : "image/jpeg";
        }
        if (!TextUtils.isEmpty(mimeType) && BlackBoxMediaContract.mediaTypeForMime(mimeType) != mediaType) {
            throw new IOException("MIME type does not match media collection");
        }
        String safeName = buildSafeDisplayName(displayName, mimeType, mediaType);
        String relativePath = normalizeRelativePath(values.getAsString(BlackBoxMediaContract.COL_RELATIVE_PATH), mediaType);
        File targetDir = resolveTargetDir(userId, relativePath, mediaType);
        BzFileUtils.mkdirs(targetDir);
        if (!isSafeMediaPath(userId, mediaType, targetDir, true)) {
            throw new IOException("Media target directory is outside the virtual gallery");
        }
        File targetFile = createUniqueMediaFile(userId, targetDir, safeName, mediaType);

        long rowId;
        try {
            long nowSeconds = System.currentTimeMillis() / 1000L;
            ContentValues rowValues = new ContentValues();
            rowValues.put(BlackBoxMediaContract.COL_USER_ID, userId);
            rowValues.put(BlackBoxMediaContract.COL_MEDIA_TYPE, mediaType);
            rowValues.put(BlackBoxMediaContract.COL_DISPLAY_NAME, targetFile.getName());
            rowValues.put(BlackBoxMediaContract.COL_TITLE, titleFromDisplayName(targetFile.getName()));
            rowValues.put(BlackBoxMediaContract.COL_MIME_TYPE, mimeType);
            rowValues.put(BlackBoxMediaContract.COL_SIZE, targetFile.length());
            rowValues.put(BlackBoxMediaContract.COL_DATE_ADDED, values.getAsLong(BlackBoxMediaContract.COL_DATE_ADDED) != null
                    ? values.getAsLong(BlackBoxMediaContract.COL_DATE_ADDED)
                    : nowSeconds);
            rowValues.put(BlackBoxMediaContract.COL_DATE_MODIFIED, values.getAsLong(BlackBoxMediaContract.COL_DATE_MODIFIED) != null
                    ? values.getAsLong(BlackBoxMediaContract.COL_DATE_MODIFIED)
                    : nowSeconds);
            rowValues.put(BlackBoxMediaContract.COL_DATE_TAKEN, values.getAsLong(BlackBoxMediaContract.COL_DATE_TAKEN) != null
                    ? values.getAsLong(BlackBoxMediaContract.COL_DATE_TAKEN)
                    : targetFile.lastModified());
            rowValues.put(BlackBoxMediaContract.COL_RELATIVE_PATH, relativePath);
            rowValues.put(BlackBoxMediaContract.COL_BUCKET_DISPLAY_NAME, bucketDisplayName(relativePath));
            rowValues.put(BlackBoxMediaContract.COL_BUCKET_ID, bucketId(relativePath));
            rowValues.put(BlackBoxMediaContract.COL_WIDTH, values.getAsInteger(BlackBoxMediaContract.COL_WIDTH) != null
                    ? values.getAsInteger(BlackBoxMediaContract.COL_WIDTH)
                    : 0);
            rowValues.put(BlackBoxMediaContract.COL_HEIGHT, values.getAsInteger(BlackBoxMediaContract.COL_HEIGHT) != null
                    ? values.getAsInteger(BlackBoxMediaContract.COL_HEIGHT)
                    : 0);
            rowValues.put(BlackBoxMediaContract.COL_DURATION, values.getAsLong(BlackBoxMediaContract.COL_DURATION) != null
                    ? values.getAsLong(BlackBoxMediaContract.COL_DURATION)
                    : 0L);
            rowValues.put(BlackBoxMediaContract.COL_IS_PENDING, values.getAsInteger(BlackBoxMediaContract.COL_IS_PENDING) != null
                    ? values.getAsInteger(BlackBoxMediaContract.COL_IS_PENDING)
                    : 0);
            rowValues.put(BlackBoxMediaContract.COL_DATA, buildVirtualDataPath(userId, mediaType, targetFile));
            rowValues.put(BlackBoxMediaContract.COL_CANONICAL_PATH, canonicalPath(targetFile));
            rowValues.put(BlackBoxMediaContract.COL_ROOT_PATH, mediaType == MediaStore.Files.FileColumns.MEDIA_TYPE_VIDEO
                    ? getVideosRoot(userId).getAbsolutePath()
                    : getImagesRoot(userId).getAbsolutePath());

            synchronized (DB_LOCK) {
                SQLiteDatabase database = getDatabaseLocked();
                database.beginTransaction();
                try {
                    rowId = database.insertOrThrow(BlackBoxMediaContract.TABLE_MEDIA, null, rowValues);
                    invalidateStoredStateLocked(database, userId, mediaType);
                    database.setTransactionSuccessful();
                } finally {
                    database.endTransaction();
                }
            }
        } catch (RuntimeException error) {
            targetFile.delete();
            throw new IOException("Failed to index media file", error);
        }
        return BlackBoxMediaContract.buildPrivateItemUri(mediaType, rowId, userId);
    }

    public static int update(int userId, Uri uri, ContentValues values, String selection, String[] selectionArgs) {
        if (!isSafeSelection(selection) || values == null || values.size() == 0) {
            return 0;
        }
        ContentValues mutableValues = new ContentValues(values);
        for (String key : new HashSet<>(mutableValues.keySet())) {
            if (!isMutableMetadataColumn(key)) {
                mutableValues.remove(key);
            }
        }
        if (mutableValues.size() == 0) {
            return 0;
        }
        int mediaType = resolveMediaType(uri);
        synchronized (DB_LOCK) {
            SQLiteDatabase database = getDatabaseLocked();
            String finalSelection = buildSelection(uri, userId, mediaType, selection);
            int updated;
            try {
                updated = database.update(BlackBoxMediaContract.TABLE_MEDIA, mutableValues, finalSelection, selectionArgs);
            } catch (RuntimeException error) {
                Slog.w(TAG, "Media update selection failed: " + error.getMessage());
                return 0;
            }
            return updated;
        }
    }

    public static int delete(int userId, Uri uri, String selection, String[] selectionArgs) {
        if (!isSafeSelection(selection)) {
            return 0;
        }
        int mediaType = resolveMediaType(uri);
        synchronized (DB_LOCK) {
            SQLiteDatabase database = getDatabaseLocked();
            String finalSelection = buildSelection(uri, userId, mediaType, selection);
            List<BlackBoxMediaEntry> entries;
            try {
                entries = queryEntriesLocked(database, finalSelection, selectionArgs, null);
            } catch (RuntimeException error) {
                Slog.w(TAG, "Media delete selection failed: " + error.getMessage());
                return 0;
            }
            int deleted = 0;
            for (BlackBoxMediaEntry entry : entries) {
                File file = getSafeMediaFilePath(userId, entry);
                if (file == null) {
                    continue;
                }
                if (file.isFile() && !file.delete()) {
                    continue;
                }
                deleted += database.delete(
                        BlackBoxMediaContract.TABLE_MEDIA,
                        BlackBoxMediaContract.COL_USER_ID + "=? AND " + BlackBoxMediaContract.COL_ID + "=?",
                        new String[]{String.valueOf(userId), String.valueOf(entry.getId())}
                );
            }
            if (deleted > 0) {
                invalidateStoredStateLocked(database, userId, mediaType);
            }
            return deleted;
        }
    }

    public static ParcelFileDescriptor openFile(int userId, Uri uri, String mode) throws IOException {
        BlackBoxMediaEntry entry = getEntry(userId, BlackBoxMediaContract.getIdFromUri(uri));
        if (entry == null) {
            throw new IOException("Media entry not found");
        }
        File file = resolveSafeMediaFile(userId, entry);
        if (file == null || !file.isFile()) {
            throw new IOException("Media file is missing");
        }
        if (isWriteMode(mode)) {
            invalidateStoredState(userId, entry.getMediaType());
        }
        return ParcelFileDescriptor.open(file, ParcelFileDescriptor.parseMode(mode));
    }

    public static String getType(int userId, Uri uri) {
        boolean itemUri = isItemUri(uri);
        long rowId = BlackBoxMediaContract.getIdFromUri(uri);
        if (itemUri && rowId <= 0) {
            return null;
        }
        BlackBoxMediaEntry entry = itemUri ? getEntry(userId, rowId) : null;
        if (entry == null) {
            if (itemUri) {
                return null;
            }
            int mediaType = resolveMediaType(uri);
            if (mediaType == MediaStore.Files.FileColumns.MEDIA_TYPE_IMAGE) {
                return "vnd.android.cursor.dir/image";
            }
            if (mediaType == MediaStore.Files.FileColumns.MEDIA_TYPE_VIDEO) {
                return "vnd.android.cursor.dir/video";
            }
            return "vnd.android.cursor.dir/file";
        }
        return entry.getMimeType();
    }

    private static void ensureFresh(int userId, int mediaType) {
        synchronized (DB_LOCK) {
            SQLiteDatabase database = getDatabaseLocked();
            if (mediaType == MediaStore.Files.FileColumns.MEDIA_TYPE_IMAGE || mediaType == MediaStore.Files.FileColumns.MEDIA_TYPE_NONE) {
                maybeRescanRootLocked(database, userId, MediaStore.Files.FileColumns.MEDIA_TYPE_IMAGE, getImagesRoot(userId));
            }
            if (mediaType == MediaStore.Files.FileColumns.MEDIA_TYPE_VIDEO || mediaType == MediaStore.Files.FileColumns.MEDIA_TYPE_NONE) {
                maybeRescanRootLocked(database, userId, MediaStore.Files.FileColumns.MEDIA_TYPE_VIDEO, getVideosRoot(userId));
            }
        }
    }

    private static void maybeRescanRootLocked(SQLiteDatabase database, int userId, int mediaType, File root) {
        ensureRootExists(root);
        RootState currentState = RootState.compute(userId, mediaType, root);
        RootState storedState = loadStoredStateLocked(database, userId, root.getAbsolutePath());
        if (!currentState.sameAs(storedState)) {
            scanRootLocked(database, userId, mediaType, root);
        }
    }

    private static void scanRootLocked(SQLiteDatabase database, int userId, int mediaType, File root) {
        ensureRootExists(root);
        List<File> files = collectMediaFiles(userId, root, mediaType);
        Set<String> seenCanonicalPaths = new HashSet<>();
        database.beginTransaction();
        try {
            for (File file : files) {
                BlackBoxMediaEntry entry = upsertFileLocked(database, userId, file, mediaType, null);
                seenCanonicalPaths.add(entry.getCanonicalPath());
            }
            cleanupMissingRowsLocked(database, userId, root.getAbsolutePath(), seenCanonicalPaths);
            saveRootStateLocked(database, userId, root.getAbsolutePath(), RootState.compute(userId, mediaType, root));
            database.setTransactionSuccessful();
        } finally {
            database.endTransaction();
        }
    }

    private static void cleanupMissingRowsLocked(SQLiteDatabase database, int userId, String rootPath, Set<String> seenCanonicalPaths) {
        try (Cursor cursor = database.query(
                BlackBoxMediaContract.TABLE_MEDIA,
                new String[]{BlackBoxMediaContract.COL_ID, BlackBoxMediaContract.COL_CANONICAL_PATH},
                BlackBoxMediaContract.COL_USER_ID + "=? AND " + BlackBoxMediaContract.COL_ROOT_PATH + "=?",
                new String[]{String.valueOf(userId), rootPath},
                null,
                null,
                null
        )) {
            while (cursor.moveToNext()) {
                long rowId = cursor.getLong(0);
                String canonicalPath = cursor.getString(1);
                if (!seenCanonicalPaths.contains(canonicalPath)) {
                    database.delete(
                            BlackBoxMediaContract.TABLE_MEDIA,
                            BlackBoxMediaContract.COL_ID + "=?",
                            new String[]{String.valueOf(rowId)}
                    );
                }
            }
        }
    }

    private static BlackBoxMediaEntry upsertFile(int userId, File file, int mediaType, String forcedMimeType) {
        synchronized (DB_LOCK) {
            return upsertFileLocked(getDatabaseLocked(), userId, file, mediaType, forcedMimeType);
        }
    }

    private static BlackBoxMediaEntry upsertFileLocked(SQLiteDatabase database, int userId, File file, int mediaType, String forcedMimeType) {
        ensureRootExists(file.getParentFile());
        String canonicalPath = canonicalPath(file);
        String relativePath = buildRelativePath(userId, file, mediaType);
        MediaMetadata metadata = readMetadata(file, mediaType, forcedMimeType);
        long dateAddedSeconds = Math.max(1L, System.currentTimeMillis() / 1000L);
        long dateModifiedSeconds = Math.max(1L, file.lastModified() / 1000L);
        long dateTaken = file.lastModified();

        ContentValues values = new ContentValues();
        values.put(BlackBoxMediaContract.COL_USER_ID, userId);
        values.put(BlackBoxMediaContract.COL_MEDIA_TYPE, mediaType);
        values.put(BlackBoxMediaContract.COL_DISPLAY_NAME, file.getName());
        values.put(BlackBoxMediaContract.COL_TITLE, titleFromDisplayName(file.getName()));
        values.put(BlackBoxMediaContract.COL_MIME_TYPE, metadata.mimeType);
        values.put(BlackBoxMediaContract.COL_SIZE, file.length());
        values.put(BlackBoxMediaContract.COL_DATE_ADDED, dateAddedSeconds);
        values.put(BlackBoxMediaContract.COL_DATE_MODIFIED, dateModifiedSeconds);
        values.put(BlackBoxMediaContract.COL_DATE_TAKEN, dateTaken);
        values.put(BlackBoxMediaContract.COL_RELATIVE_PATH, relativePath);
        values.put(BlackBoxMediaContract.COL_BUCKET_DISPLAY_NAME, bucketDisplayName(relativePath));
        values.put(BlackBoxMediaContract.COL_BUCKET_ID, bucketId(relativePath));
        values.put(BlackBoxMediaContract.COL_WIDTH, metadata.width);
        values.put(BlackBoxMediaContract.COL_HEIGHT, metadata.height);
        values.put(BlackBoxMediaContract.COL_DURATION, metadata.duration);
        values.put(BlackBoxMediaContract.COL_IS_PENDING, 0);
        values.put(BlackBoxMediaContract.COL_DATA, buildVirtualDataPath(userId, mediaType, file));
        values.put(BlackBoxMediaContract.COL_CANONICAL_PATH, canonicalPath);
        values.put(BlackBoxMediaContract.COL_ROOT_PATH, mediaType == MediaStore.Files.FileColumns.MEDIA_TYPE_VIDEO
                ? getVideosRoot(userId).getAbsolutePath()
                : getImagesRoot(userId).getAbsolutePath());

        Long existingId = findRowIdByCanonicalPathLocked(database, userId, canonicalPath);
        long rowId;
        if (existingId != null) {
            int isPending = 0;
            try (Cursor cursor = database.query(
                    BlackBoxMediaContract.TABLE_MEDIA,
                    new String[]{
                            BlackBoxMediaContract.COL_TITLE,
                            BlackBoxMediaContract.COL_DATE_ADDED,
                            BlackBoxMediaContract.COL_DATE_TAKEN,
                            BlackBoxMediaContract.COL_IS_PENDING
                    },
                    BlackBoxMediaContract.COL_ID + "=?",
                    new String[]{String.valueOf(existingId)},
                    null,
                    null,
                    null
            )) {
                if (cursor.moveToFirst()) {
                    if (cursor.isNull(0)) {
                        values.putNull(BlackBoxMediaContract.COL_TITLE);
                    } else {
                        values.put(BlackBoxMediaContract.COL_TITLE, cursor.getString(0));
                    }
                    dateAddedSeconds = cursor.getLong(1);
                    dateTaken = cursor.getLong(2);
                    isPending = cursor.getInt(3);
                }
            }
            values.put(BlackBoxMediaContract.COL_DATE_ADDED, dateAddedSeconds);
            values.put(BlackBoxMediaContract.COL_DATE_TAKEN, dateTaken);
            values.put(BlackBoxMediaContract.COL_IS_PENDING, isPending);
            database.update(
                    BlackBoxMediaContract.TABLE_MEDIA,
                    values,
                    BlackBoxMediaContract.COL_ID + "=?",
                    new String[]{String.valueOf(existingId)}
            );
            rowId = existingId;
        } else {
            rowId = database.insertOrThrow(BlackBoxMediaContract.TABLE_MEDIA, null, values);
        }
        return new BlackBoxMediaEntry(
                rowId,
                userId,
                mediaType,
                file.getName(),
                values.getAsString(BlackBoxMediaContract.COL_TITLE),
                metadata.mimeType,
                file.length(),
                values.getAsLong(BlackBoxMediaContract.COL_DATE_ADDED),
                values.getAsLong(BlackBoxMediaContract.COL_DATE_MODIFIED),
                values.getAsLong(BlackBoxMediaContract.COL_DATE_TAKEN),
                relativePath,
                bucketDisplayName(relativePath),
                bucketId(relativePath),
                metadata.width,
                metadata.height,
                metadata.duration,
                values.getAsInteger(BlackBoxMediaContract.COL_IS_PENDING),
                file.getAbsolutePath(),
                canonicalPath,
                values.getAsString(BlackBoxMediaContract.COL_ROOT_PATH)
        );
    }

    private static List<BlackBoxMediaEntry> queryEntriesLocked(SQLiteDatabase database, String selection, String[] selectionArgs, String sortOrder) {
        List<BlackBoxMediaEntry> entries = new ArrayList<>();
        try (Cursor cursor = database.query(
                BlackBoxMediaContract.TABLE_MEDIA,
                null,
                selection,
                selectionArgs,
                null,
                null,
                sortOrder
        )) {
            while (cursor.moveToNext()) {
                BlackBoxMediaEntry entry = readEntry(cursor);
                if (entry != null) {
                    entries.add(entry);
                }
            }
        }
        return entries;
    }

    private static BlackBoxMediaEntry readEntry(Cursor cursor) {
        long id = cursor.getLong(cursor.getColumnIndexOrThrow(BlackBoxMediaContract.COL_ID));
        int userId = cursor.getInt(cursor.getColumnIndexOrThrow(BlackBoxMediaContract.COL_USER_ID));
        int mediaType = cursor.getInt(cursor.getColumnIndexOrThrow(BlackBoxMediaContract.COL_MEDIA_TYPE));
        String storedPath = cursor.getString(cursor.getColumnIndexOrThrow(BlackBoxMediaContract.COL_DATA));
        String storedRelativePath = cursor.getString(cursor.getColumnIndexOrThrow(BlackBoxMediaContract.COL_RELATIVE_PATH));
        String storedDisplayName = cursor.getString(cursor.getColumnIndexOrThrow(BlackBoxMediaContract.COL_DISPLAY_NAME));
        if (!isSupportedMediaType(mediaType) || TextUtils.isEmpty(storedPath)
                || TextUtils.isEmpty(storedRelativePath) || TextUtils.isEmpty(storedDisplayName)) {
            return null;
        }
        String relativePath = storedRelativePath.replace('\\', '/');
        if (!relativePath.endsWith("/")) {
            relativePath += "/";
        }
        if (!relativePath.equals(normalizeRelativePath(relativePath, mediaType))) {
            return null;
        }
        File file = new File(new File(BEnvironment.getExternalUserDir(userId), relativePath), storedDisplayName);
        if (!isSafeMediaPath(userId, mediaType, file, false) || !file.isFile() || isSymbolicLink(file)) {
            return null;
        }
        File root = getMediaRoot(userId, mediaType);
        String actualRelativePath = buildRelativePath(userId, file, mediaType);
        String displayName = file.getName();
        if (!relativePath.equals(actualRelativePath)
                || !displayName.equals(storedDisplayName)
                || !storedPath.equals(buildVirtualDataPath(userId, mediaType, file))) {
            return null;
        }
        String mimeType = cursor.getString(cursor.getColumnIndexOrThrow(BlackBoxMediaContract.COL_MIME_TYPE));
        if (TextUtils.isEmpty(mimeType)) {
            mimeType = BlackBoxMediaContract.inferMimeType(file);
        }
        return new BlackBoxMediaEntry(
                id,
                userId,
                mediaType,
                displayName,
                cursor.getString(cursor.getColumnIndexOrThrow(BlackBoxMediaContract.COL_TITLE)),
                mimeType,
                file.length(),
                cursor.getLong(cursor.getColumnIndexOrThrow(BlackBoxMediaContract.COL_DATE_ADDED)),
                cursor.getLong(cursor.getColumnIndexOrThrow(BlackBoxMediaContract.COL_DATE_MODIFIED)),
                cursor.getLong(cursor.getColumnIndexOrThrow(BlackBoxMediaContract.COL_DATE_TAKEN)),
                actualRelativePath,
                bucketDisplayName(actualRelativePath),
                bucketId(actualRelativePath),
                cursor.getInt(cursor.getColumnIndexOrThrow(BlackBoxMediaContract.COL_WIDTH)),
                cursor.getInt(cursor.getColumnIndexOrThrow(BlackBoxMediaContract.COL_HEIGHT)),
                cursor.getLong(cursor.getColumnIndexOrThrow(BlackBoxMediaContract.COL_DURATION)),
                cursor.getInt(cursor.getColumnIndexOrThrow(BlackBoxMediaContract.COL_IS_PENDING)),
                file.getAbsolutePath(),
                canonicalPath(file),
                root.getAbsolutePath()
        );
    }

    private static String buildSelection(Uri uri, int userId, int mediaType, String selection) {
        StringBuilder builder = new StringBuilder();
        builder.append(BlackBoxMediaContract.COL_USER_ID).append("=").append(userId);
        if (mediaType != MediaStore.Files.FileColumns.MEDIA_TYPE_NONE) {
            builder.append(" AND ").append(BlackBoxMediaContract.COL_MEDIA_TYPE).append("=").append(mediaType);
        }
        if (isItemUri(uri)) {
            long rowId = BlackBoxMediaContract.getIdFromUri(uri);
            if (rowId > 0) {
                builder.append(" AND ").append(BlackBoxMediaContract.COL_ID).append("=").append(rowId);
            } else {
                // A malformed item URI must never widen into a collection query or mutation.
                builder.append(" AND 0");
            }
        }
        if (!TextUtils.isEmpty(selection) && !TextUtils.isEmpty(selection.trim())) {
            builder.append(" AND (").append(selection).append(")");
        }
        return builder.toString();
    }

    private static boolean isItemUri(Uri uri) {
        if (uri == null) {
            return false;
        }
        int pathSegmentCount = uri.getPathSegments().size();
        if (BlackBoxMediaContract.isImagesUri(uri) || BlackBoxMediaContract.isVideosUri(uri)) {
            return pathSegmentCount > 3;
        }
        return BlackBoxMediaContract.isFilesUri(uri) && pathSegmentCount > 2;
    }

    private static boolean isSafeSelection(String selection) {
        if (TextUtils.isEmpty(selection)) {
            return true;
        }
        int depth = 0;
        char quote = 0;
        boolean bracketQuoted = false;
        for (int i = 0; i < selection.length(); i++) {
            char current = selection.charAt(i);
            char next = i + 1 < selection.length() ? selection.charAt(i + 1) : 0;
            if (bracketQuoted) {
                if (current == ']') {
                    bracketQuoted = false;
                }
                continue;
            }
            if (quote != 0) {
                if (current == quote) {
                    if (next == quote) {
                        i++;
                    } else {
                        quote = 0;
                    }
                }
                continue;
            }
            if (current == '\0' || current == ';'
                    || (current == '-' && next == '-')
                    || (current == '/' && next == '*')) {
                return false;
            }
            if (current == '_' || Character.isLetter(current)) {
                int end = i + 1;
                while (end < selection.length()) {
                    char tokenChar = selection.charAt(end);
                    if (!(tokenChar == '_' || Character.isLetterOrDigit(tokenChar))) {
                        break;
                    }
                    end++;
                }
                String identifier = selection.substring(i, end).toLowerCase(Locale.ROOT);
                if ("select".equals(identifier)
                        || "canonical_path".equals(identifier)
                        || "root_path".equals(identifier)
                        || "user_id".equals(identifier)
                        || "sqlite_master".equals(identifier)
                        || "sqlite_schema".equals(identifier)
                        || "sqlite_sequence".equals(identifier)) {
                    return false;
                }
                i = end - 1;
                continue;
            }
            if (current == '\'' || current == '"' || current == '`') {
                quote = current;
            } else if (current == '[') {
                bracketQuoted = true;
            } else if (current == '(') {
                depth++;
            } else if (current == ')') {
                depth--;
                if (depth < 0) {
                    return false;
                }
            }
        }
        return depth == 0 && quote == 0 && !bracketQuoted;
    }

    private static String normalizeSortOrder(String sortOrder) {
        String fallback = BlackBoxMediaContract.COL_DATE_MODIFIED + " DESC, "
                + BlackBoxMediaContract.COL_ID + " DESC";
        if (TextUtils.isEmpty(sortOrder)) {
            return fallback;
        }
        String[] terms = sortOrder.split(",", -1);
        StringBuilder normalized = new StringBuilder();
        for (String term : terms) {
            String[] tokens = term.trim().split("\\s+");
            if (tokens.length < 1 || tokens.length > 2 || !isPublicSortColumn(tokens[0])) {
                return fallback;
            }
            if (tokens.length == 2 && !("ASC".equalsIgnoreCase(tokens[1]) || "DESC".equalsIgnoreCase(tokens[1]))) {
                return fallback;
            }
            if (normalized.length() > 0) {
                normalized.append(", ");
            }
            normalized.append(tokens[0]);
            if (tokens.length == 2) {
                normalized.append(' ').append(tokens[1].toUpperCase(Locale.ROOT));
            }
        }
        return normalized.length() == 0 ? fallback : normalized.toString();
    }

    private static boolean isSqlIdentifier(String identifier) {
        if (TextUtils.isEmpty(identifier)) {
            return false;
        }
        char first = identifier.charAt(0);
        if (!(first == '_' || Character.isLetter(first))) {
            return false;
        }
        for (int i = 1; i < identifier.length(); i++) {
            char current = identifier.charAt(i);
            if (!(current == '_' || Character.isLetterOrDigit(current))) {
                return false;
            }
        }
        return true;
    }

    private static boolean isPublicSortColumn(String column) {
        if (!isSqlIdentifier(column)) {
            return false;
        }
        return BlackBoxMediaContract.COL_ID.equals(column)
                || BlackBoxMediaContract.COL_MEDIA_TYPE.equals(column)
                || BlackBoxMediaContract.COL_DISPLAY_NAME.equals(column)
                || BlackBoxMediaContract.COL_TITLE.equals(column)
                || BlackBoxMediaContract.COL_MIME_TYPE.equals(column)
                || BlackBoxMediaContract.COL_SIZE.equals(column)
                || BlackBoxMediaContract.COL_DATE_ADDED.equals(column)
                || BlackBoxMediaContract.COL_DATE_MODIFIED.equals(column)
                || BlackBoxMediaContract.COL_DATE_TAKEN.equals(column)
                || BlackBoxMediaContract.COL_RELATIVE_PATH.equals(column)
                || BlackBoxMediaContract.COL_BUCKET_DISPLAY_NAME.equals(column)
                || BlackBoxMediaContract.COL_BUCKET_ID.equals(column)
                || BlackBoxMediaContract.COL_WIDTH.equals(column)
                || BlackBoxMediaContract.COL_HEIGHT.equals(column)
                || BlackBoxMediaContract.COL_DURATION.equals(column)
                || BlackBoxMediaContract.COL_IS_PENDING.equals(column)
                || BlackBoxMediaContract.COL_DATA.equals(column);
    }

    private static boolean isMutableMetadataColumn(String column) {
        return BlackBoxMediaContract.COL_TITLE.equals(column)
                || BlackBoxMediaContract.COL_DATE_ADDED.equals(column)
                || BlackBoxMediaContract.COL_DATE_MODIFIED.equals(column)
                || BlackBoxMediaContract.COL_DATE_TAKEN.equals(column)
                || BlackBoxMediaContract.COL_WIDTH.equals(column)
                || BlackBoxMediaContract.COL_HEIGHT.equals(column)
                || BlackBoxMediaContract.COL_DURATION.equals(column)
                || BlackBoxMediaContract.COL_IS_PENDING.equals(column);
    }

    private static int resolveMediaType(Uri uri) {
        if (BlackBoxMediaContract.isImagesUri(uri)) {
            return MediaStore.Files.FileColumns.MEDIA_TYPE_IMAGE;
        }
        if (BlackBoxMediaContract.isVideosUri(uri)) {
            return MediaStore.Files.FileColumns.MEDIA_TYPE_VIDEO;
        }
        return MediaStore.Files.FileColumns.MEDIA_TYPE_NONE;
    }

    private static Long findRowIdByCanonicalPathLocked(SQLiteDatabase database, int userId, String canonicalPath) {
        try (Cursor cursor = database.query(
                BlackBoxMediaContract.TABLE_MEDIA,
                new String[]{BlackBoxMediaContract.COL_ID},
                BlackBoxMediaContract.COL_USER_ID + "=? AND " + BlackBoxMediaContract.COL_CANONICAL_PATH + "=?",
                new String[]{String.valueOf(userId), canonicalPath},
                null,
                null,
                null
        )) {
            if (cursor.moveToFirst()) {
                return cursor.getLong(0);
            }
        }
        return null;
    }

    private static RootState loadStoredStateLocked(SQLiteDatabase database, int userId, String rootPath) {
        try (Cursor cursor = database.query(
                BlackBoxMediaContract.TABLE_SCAN_STATE,
                null,
                BlackBoxMediaContract.STATE_COL_USER_ID + "=? AND " + BlackBoxMediaContract.STATE_COL_ROOT_PATH + "=?",
                new String[]{String.valueOf(userId), rootPath},
                null,
                null,
                null
        )) {
            if (cursor.moveToFirst()) {
                return new RootState(
                        cursor.getLong(cursor.getColumnIndexOrThrow(BlackBoxMediaContract.STATE_COL_ROOT_LAST_MODIFIED)),
                        cursor.getInt(cursor.getColumnIndexOrThrow(BlackBoxMediaContract.STATE_COL_FILE_COUNT)),
                        cursor.getLong(cursor.getColumnIndexOrThrow(BlackBoxMediaContract.STATE_COL_FINGERPRINT))
                );
            }
        }
        return RootState.EMPTY;
    }

    private static void saveRootStateLocked(SQLiteDatabase database, int userId, String rootPath, RootState state) {
        ContentValues values = new ContentValues();
        values.put(BlackBoxMediaContract.STATE_COL_USER_ID, userId);
        values.put(BlackBoxMediaContract.STATE_COL_ROOT_PATH, rootPath);
        values.put(BlackBoxMediaContract.STATE_COL_ROOT_LAST_MODIFIED, state.rootLastModified);
        values.put(BlackBoxMediaContract.STATE_COL_FILE_COUNT, state.fileCount);
        values.put(BlackBoxMediaContract.STATE_COL_FINGERPRINT, state.fingerprint);
        int updated = database.update(
                BlackBoxMediaContract.TABLE_SCAN_STATE,
                values,
                BlackBoxMediaContract.STATE_COL_USER_ID + "=? AND " + BlackBoxMediaContract.STATE_COL_ROOT_PATH + "=?",
                new String[]{String.valueOf(userId), rootPath}
        );
        if (updated == 0) {
            database.insert(BlackBoxMediaContract.TABLE_SCAN_STATE, null, values);
        }
    }

    private static void invalidateStoredState(int userId, int mediaType) {
        synchronized (DB_LOCK) {
            invalidateStoredStateLocked(getDatabaseLocked(), userId, mediaType);
        }
    }

    private static void invalidateStoredStateLocked(SQLiteDatabase database, int userId, int mediaType) {
        if (mediaType == MediaStore.Files.FileColumns.MEDIA_TYPE_IMAGE
                || mediaType == MediaStore.Files.FileColumns.MEDIA_TYPE_NONE) {
            database.delete(BlackBoxMediaContract.TABLE_SCAN_STATE,
                    BlackBoxMediaContract.STATE_COL_USER_ID + "=? AND " + BlackBoxMediaContract.STATE_COL_ROOT_PATH + "=?",
                    new String[]{String.valueOf(userId), getImagesRoot(userId).getAbsolutePath()});
        }
        if (mediaType == MediaStore.Files.FileColumns.MEDIA_TYPE_VIDEO
                || mediaType == MediaStore.Files.FileColumns.MEDIA_TYPE_NONE) {
            database.delete(BlackBoxMediaContract.TABLE_SCAN_STATE,
                    BlackBoxMediaContract.STATE_COL_USER_ID + "=? AND " + BlackBoxMediaContract.STATE_COL_ROOT_PATH + "=?",
                    new String[]{String.valueOf(userId), getVideosRoot(userId).getAbsolutePath()});
        }
    }

    private static boolean isWriteMode(String mode) {
        return !TextUtils.isEmpty(mode)
                && (mode.indexOf('w') >= 0 || mode.indexOf('a') >= 0 || mode.indexOf('+') >= 0);
    }

    private static SQLiteDatabase getDatabaseLocked() {
        if (sDatabase != null && sDatabase.isOpen()) {
            return sDatabase;
        }
        BEnvironment.load();
        File databaseFile = new File(BEnvironment.getSystemDir(), DATABASE_NAME);
        sDatabase = SQLiteDatabase.openOrCreateDatabase(databaseFile, null);
        ensureSchemaLocked(sDatabase);
        return sDatabase;
    }

    private static void ensureSchemaLocked(SQLiteDatabase database) {
        int oldVersion = database.getVersion();
        if (oldVersion == DATABASE_VERSION) {
            return;
        }
        if (oldVersion > DATABASE_VERSION) {
            throw new IllegalStateException("Media index database is newer than this build");
        }
        database.execSQL(
                "CREATE TABLE IF NOT EXISTS " + BlackBoxMediaContract.TABLE_MEDIA + " ("
                        + BlackBoxMediaContract.COL_ID + " INTEGER PRIMARY KEY AUTOINCREMENT, "
                        + BlackBoxMediaContract.COL_USER_ID + " INTEGER NOT NULL, "
                        + BlackBoxMediaContract.COL_MEDIA_TYPE + " INTEGER NOT NULL, "
                        + BlackBoxMediaContract.COL_DISPLAY_NAME + " TEXT NOT NULL, "
                        + BlackBoxMediaContract.COL_TITLE + " TEXT, "
                        + BlackBoxMediaContract.COL_MIME_TYPE + " TEXT, "
                        + BlackBoxMediaContract.COL_SIZE + " INTEGER NOT NULL DEFAULT 0, "
                        + BlackBoxMediaContract.COL_DATE_ADDED + " INTEGER NOT NULL DEFAULT 0, "
                        + BlackBoxMediaContract.COL_DATE_MODIFIED + " INTEGER NOT NULL DEFAULT 0, "
                        + BlackBoxMediaContract.COL_DATE_TAKEN + " INTEGER NOT NULL DEFAULT 0, "
                        + BlackBoxMediaContract.COL_RELATIVE_PATH + " TEXT NOT NULL, "
                        + BlackBoxMediaContract.COL_BUCKET_DISPLAY_NAME + " TEXT, "
                        + BlackBoxMediaContract.COL_BUCKET_ID + " INTEGER NOT NULL DEFAULT 0, "
                        + BlackBoxMediaContract.COL_WIDTH + " INTEGER NOT NULL DEFAULT 0, "
                        + BlackBoxMediaContract.COL_HEIGHT + " INTEGER NOT NULL DEFAULT 0, "
                        + BlackBoxMediaContract.COL_DURATION + " INTEGER NOT NULL DEFAULT 0, "
                        + BlackBoxMediaContract.COL_IS_PENDING + " INTEGER NOT NULL DEFAULT 0, "
                        + BlackBoxMediaContract.COL_DATA + " TEXT NOT NULL, "
                        + BlackBoxMediaContract.COL_CANONICAL_PATH + " TEXT NOT NULL, "
                        + BlackBoxMediaContract.COL_ROOT_PATH + " TEXT NOT NULL"
                        + ")"
        );
        database.execSQL(
                "CREATE UNIQUE INDEX IF NOT EXISTS idx_media_user_path ON "
                        + BlackBoxMediaContract.TABLE_MEDIA + "("
                        + BlackBoxMediaContract.COL_USER_ID + ", "
                        + BlackBoxMediaContract.COL_CANONICAL_PATH + ")"
        );
        database.execSQL(
                "CREATE INDEX IF NOT EXISTS idx_media_user_type ON "
                        + BlackBoxMediaContract.TABLE_MEDIA + "("
                        + BlackBoxMediaContract.COL_USER_ID + ", "
                        + BlackBoxMediaContract.COL_MEDIA_TYPE + ")"
        );
        database.execSQL(
                "CREATE TABLE IF NOT EXISTS " + BlackBoxMediaContract.TABLE_SCAN_STATE + " ("
                        + BlackBoxMediaContract.STATE_COL_USER_ID + " INTEGER NOT NULL, "
                        + BlackBoxMediaContract.STATE_COL_ROOT_PATH + " TEXT NOT NULL, "
                        + BlackBoxMediaContract.STATE_COL_ROOT_LAST_MODIFIED + " INTEGER NOT NULL DEFAULT 0, "
                        + BlackBoxMediaContract.STATE_COL_FILE_COUNT + " INTEGER NOT NULL DEFAULT 0, "
                        + BlackBoxMediaContract.STATE_COL_FINGERPRINT + " INTEGER NOT NULL DEFAULT 0, "
                        + "PRIMARY KEY (" + BlackBoxMediaContract.STATE_COL_USER_ID + ", " + BlackBoxMediaContract.STATE_COL_ROOT_PATH + ")"
                        + ")"
        );
        if (oldVersion > 0) {
            // Rebuild the derived index from each user's media roots; older rows could have
            // been modified through the former unrestricted ContentProvider update path.
            database.delete(BlackBoxMediaContract.TABLE_MEDIA, null, null);
            database.delete(BlackBoxMediaContract.TABLE_SCAN_STATE, null, null);
        }
        database.setVersion(DATABASE_VERSION);
    }

    private static void ensureRoots(int userId) {
        ensureRootExists(getImagesRoot(userId));
        ensureRootExists(getVideosRoot(userId));
    }

    private static void ensureRootExists(File root) {
        if (root != null && !root.exists()) {
            BzFileUtils.mkdirs(root);
        }
    }

    private static String canonicalPath(File file) {
        try {
            return file.getCanonicalPath();
        } catch (IOException e) {
            return file.getAbsolutePath();
        }
    }

    private static boolean isSymbolicLink(File file) {
        try {
            return BzFileUtils.isSymlink(file);
        } catch (IOException error) {
            return true;
        }
    }

    private static List<File> collectMediaFiles(int userId, File root, int mediaType) {
        List<File> files = new ArrayList<>();
        if (root == null || !root.exists() || !isSafeMediaPath(userId, mediaType, root, true)) {
            return files;
        }
        ArrayDeque<File> stack = new ArrayDeque<>();
        stack.push(root);
        while (!stack.isEmpty()) {
            File current = stack.pop();
            File[] children = current.listFiles();
            if (children == null) {
                continue;
            }
            for (File child : children) {
                if (isSymbolicLink(child) || !isSafeMediaPath(userId, mediaType, child, false)) {
                    continue;
                }
                if (child.isDirectory()) {
                    stack.push(child);
                } else if (child.isFile()) {
                    String mimeType = BlackBoxMediaContract.inferMimeType(child);
                    if (BlackBoxMediaContract.mediaTypeForMime(mimeType) == mediaType) {
                        files.add(child);
                    }
                }
            }
        }
        return files;
    }

    private static String queryDisplayName(Context context, Uri uri) {
        try (Cursor cursor = context.getContentResolver().query(uri,
                new String[]{MediaStore.MediaColumns.DISPLAY_NAME},
                null,
                null,
                null)) {
            if (cursor != null && cursor.moveToFirst()) {
                return cursor.getString(0);
            }
        } catch (Exception e) {
            Slog.w(TAG, "Failed to query display name: " + e.getMessage());
        }
        String lastSegment = uri.getLastPathSegment();
        if (TextUtils.isEmpty(lastSegment)) {
            return null;
        }
        int slash = lastSegment.lastIndexOf('/');
        return slash >= 0 ? lastSegment.substring(slash + 1) : lastSegment;
    }

    private static String guessMimeFromName(String displayName) {
        if (TextUtils.isEmpty(displayName)) {
            return null;
        }
        String extension = MimeTypeMap.getFileExtensionFromUrl(displayName);
        if (TextUtils.isEmpty(extension)) {
            int dotIndex = displayName.lastIndexOf('.');
            if (dotIndex >= 0 && dotIndex < displayName.length() - 1) {
                extension = displayName.substring(dotIndex + 1);
            }
        }
        if (TextUtils.isEmpty(extension)) {
            return null;
        }
        return MimeTypeMap.getSingleton().getMimeTypeFromExtension(extension.toLowerCase(Locale.ROOT));
    }

    private static boolean isGenericMimeType(String mimeType) {
        if (TextUtils.isEmpty(mimeType)) {
            return true;
        }
        String normalized = mimeType.toLowerCase(Locale.ROOT).trim();
        int parametersStart = normalized.indexOf(';');
        if (parametersStart >= 0) {
            normalized = normalized.substring(0, parametersStart).trim();
        }
        return "application/octet-stream".equals(normalized)
                || "binary/octet-stream".equals(normalized)
                || "application/unknown".equals(normalized)
                || "application/x-unknown".equals(normalized)
                || "*/*".equals(normalized);
    }

    private static String buildSafeDisplayName(String displayName, String mimeType, int mediaType) {
        String cleaned = TextUtils.isEmpty(displayName) ? "media_" + System.currentTimeMillis() : displayName.trim();
        cleaned = cleaned.replaceAll("[\\\\/:*?\"<>|\\p{Cntrl}]+", "_");
        if (TextUtils.isEmpty(cleaned) || ".".equals(cleaned) || "..".equals(cleaned)) {
            cleaned = mediaType == MediaStore.Files.FileColumns.MEDIA_TYPE_VIDEO
                    ? "video_" + System.currentTimeMillis()
                    : "image_" + System.currentTimeMillis();
        }
        if (!TextUtils.isEmpty(mimeType)) {
            String extension = MimeTypeMap.getSingleton().getExtensionFromMimeType(mimeType);
            if (TextUtils.isEmpty(extension) && isSupportedMediaType(mediaType)) {
                extension = mediaType == MediaStore.Files.FileColumns.MEDIA_TYPE_VIDEO ? "mp4" : "jpg";
            }
            String guessedMimeType = guessMimeFromName(cleaned);
            if (!TextUtils.isEmpty(extension)
                    && (TextUtils.isEmpty(guessedMimeType)
                    || BlackBoxMediaContract.mediaTypeForMime(guessedMimeType) != mediaType)) {
                int dotIndex = cleaned.lastIndexOf('.');
                if (dotIndex > 0) {
                    cleaned = cleaned.substring(0, dotIndex);
                }
                cleaned = cleaned + "." + extension;
            }
        }
        return cleaned;
    }

    private static File createUniqueMediaFile(int userId, File directory, String displayName, int mediaType) throws IOException {
        String baseName = displayName;
        String extension = "";
        int dotIndex = displayName.lastIndexOf('.');
        if (dotIndex > 0) {
            baseName = displayName.substring(0, dotIndex);
            extension = displayName.substring(dotIndex);
        }
        for (int suffix = 0; suffix < 100000; suffix++) {
            String candidateName = suffix == 0 ? displayName : baseName + "_" + suffix + extension;
            File candidate = new File(directory, candidateName);
            if (!isSafeMediaPath(userId, mediaType, candidate, false)) {
                throw new IOException("Media file path is outside the virtual gallery");
            }
            if (candidate.createNewFile()) {
                if (!isSafeMediaPath(userId, mediaType, candidate, false)) {
                    candidate.delete();
                    throw new IOException("Media file path is outside the virtual gallery");
                }
                return candidate;
            }
        }
        throw new IOException("Could not allocate a unique media file name");
    }

    private static String titleFromDisplayName(String displayName) {
        if (TextUtils.isEmpty(displayName)) {
            return "";
        }
        int dotIndex = displayName.lastIndexOf('.');
        return dotIndex > 0 ? displayName.substring(0, dotIndex) : displayName;
    }

    private static String normalizeRelativePath(String relativePath, int mediaType) {
        String fallback = BlackBoxMediaContract.defaultRelativePathForMediaType(mediaType);
        if (TextUtils.isEmpty(relativePath)) {
            return fallback;
        }
        String normalized = relativePath.replace('\\', '/');
        String requiredRoot = mediaType == MediaStore.Files.FileColumns.MEDIA_TYPE_VIDEO
                ? BlackBoxMediaContract.ROOT_VIDEOS
                : BlackBoxMediaContract.ROOT_IMAGES;
        if (!normalized.startsWith(requiredRoot)) {
            return fallback;
        }
        String suffix = normalized.substring(requiredRoot.length());
        for (String segment : suffix.split("/")) {
            if (".".equals(segment) || "..".equals(segment)) {
                return fallback;
            }
        }
        if (!normalized.endsWith("/")) {
            normalized = normalized + "/";
        }
        return normalized;
    }

    private static File resolveTargetDir(int userId, String relativePath, int mediaType) {
        String normalized = normalizeRelativePath(relativePath, mediaType);
        File targetDir = new File(BEnvironment.getExternalUserDir(userId), normalized);
        return isSafeMediaPath(userId, mediaType, targetDir, true)
                ? targetDir
                : (mediaType == MediaStore.Files.FileColumns.MEDIA_TYPE_VIDEO ? getVideosRoot(userId) : getImagesRoot(userId));
    }

    private static boolean isSupportedMediaType(int mediaType) {
        return mediaType == MediaStore.Files.FileColumns.MEDIA_TYPE_IMAGE
                || mediaType == MediaStore.Files.FileColumns.MEDIA_TYPE_VIDEO;
    }

    private static File getMediaRoot(int userId, int mediaType) {
        if (mediaType == MediaStore.Files.FileColumns.MEDIA_TYPE_VIDEO) {
            return getVideosRoot(userId);
        }
        if (mediaType == MediaStore.Files.FileColumns.MEDIA_TYPE_IMAGE) {
            return getImagesRoot(userId);
        }
        return null;
    }

    private static boolean isSafeMediaPath(int userId, int mediaType, File candidate, boolean allowRoot) {
        File root = getMediaRoot(userId, mediaType);
        if (root == null || candidate == null) {
            return false;
        }
        try {
            File userRoot = BEnvironment.getExternalUserDir(userId).getCanonicalFile();
            File expectedRoot = new File(userRoot,
                    mediaType == MediaStore.Files.FileColumns.MEDIA_TYPE_VIDEO
                            ? BlackBoxMediaContract.ROOT_VIDEOS
                            : BlackBoxMediaContract.ROOT_IMAGES);
            String expectedRootPath = expectedRoot.getAbsolutePath();
            String rootPath = root.getCanonicalPath();
            if (!rootPath.equals(expectedRootPath)) {
                return false;
            }
            String candidatePath = candidate.getCanonicalPath();
            if (allowRoot && candidatePath.equals(rootPath)) {
                return true;
            }
            return candidatePath.startsWith(rootPath + File.separator);
        } catch (IOException error) {
            return false;
        }
    }

    private static File resolveSafeMediaFile(int userId, BlackBoxMediaEntry entry) {
        File file = getSafeMediaFilePath(userId, entry);
        return file != null && file.isFile() ? file : null;
    }

    private static File getSafeMediaFilePath(int userId, BlackBoxMediaEntry entry) {
        if (entry == null || !isSupportedMediaType(entry.getMediaType()) || TextUtils.isEmpty(entry.getFilePath())) {
            return null;
        }
        File file = new File(entry.getFilePath());
        return isSafeMediaPath(userId, entry.getMediaType(), file, false)
                && !isSymbolicLink(file) ? file : null;
    }

    private static String buildVirtualDataPath(BlackBoxMediaEntry entry) {
        if (entry == null || !isSupportedMediaType(entry.getMediaType())) {
            return null;
        }
        File file = resolveSafeMediaFile(entry.getUserId(), entry);
        return file == null ? null : buildVirtualDataPath(entry.getUserId(), entry.getMediaType(), file);
    }

    private static String buildVirtualDataPath(int userId, int mediaType, File file) {
        File root = getMediaRoot(userId, mediaType);
        if (file == null || root == null || !isSafeMediaPath(userId, mediaType, file, false)) {
            return null;
        }
        try {
            String rootPath = root.getCanonicalPath();
            String filePath = file.getCanonicalPath();
            String relativeFilePath = filePath.substring(rootPath.length() + 1)
                    .replace(File.separatorChar, '/');
            return "/storage/emulated/" + BlackBoxCore.getHostUserId() + "/"
                    + BlackBoxMediaContract.defaultRelativePathForMediaType(mediaType)
                    + relativeFilePath;
        } catch (IOException error) {
            return null;
        }
    }

    private static String buildRelativePath(int userId, File file, int mediaType) {
        File root = getMediaRoot(userId, mediaType);
        if (root == null || file == null || file.getParentFile() == null
                || !isSafeMediaPath(userId, mediaType, file, false)) {
            return BlackBoxMediaContract.defaultRelativePathForMediaType(mediaType);
        }
        String rootPath;
        String parentPath;
        try {
            rootPath = root.getCanonicalPath();
            parentPath = file.getParentFile().getCanonicalPath();
        } catch (IOException error) {
            return BlackBoxMediaContract.defaultRelativePathForMediaType(mediaType);
        }
        String prefix = rootPath + File.separator;
        if (!parentPath.equals(rootPath) && !parentPath.startsWith(prefix)) {
            return BlackBoxMediaContract.defaultRelativePathForMediaType(mediaType);
        }
        String suffix = parentPath.equals(rootPath) ? "" : parentPath.substring(prefix.length());
        String base = BlackBoxMediaContract.defaultRelativePathForMediaType(mediaType);
        if (TextUtils.isEmpty(suffix)) {
            return base;
        }
        return base + suffix.replace(File.separatorChar, '/') + "/";
    }

    private static String bucketDisplayName(String relativePath) {
        if (TextUtils.isEmpty(relativePath)) {
            return "BlackBoxGallery";
        }
        String normalized = relativePath;
        if (normalized.endsWith("/")) {
            normalized = normalized.substring(0, normalized.length() - 1);
        }
        int slash = normalized.lastIndexOf('/');
        return slash >= 0 ? normalized.substring(slash + 1) : normalized;
    }

    private static int bucketId(String relativePath) {
        return bucketDisplayName(relativePath).toLowerCase(Locale.ROOT).hashCode();
    }

    private static MediaMetadata readMetadata(File file, int mediaType, String forcedMimeType) {
        MediaMetadata metadata = new MediaMetadata();
        metadata.mimeType = !TextUtils.isEmpty(forcedMimeType) ? forcedMimeType : BlackBoxMediaContract.inferMimeType(file);
        if (mediaType == MediaStore.Files.FileColumns.MEDIA_TYPE_IMAGE) {
            BitmapFactory.Options options = new BitmapFactory.Options();
            options.inJustDecodeBounds = true;
            BitmapFactory.decodeFile(file.getAbsolutePath(), options);
            metadata.width = Math.max(options.outWidth, 0);
            metadata.height = Math.max(options.outHeight, 0);
            return metadata;
        }

        MediaMetadataRetriever retriever = new MediaMetadataRetriever();
        try {
            retriever.setDataSource(file.getAbsolutePath());
            metadata.width = parseInt(retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH));
            metadata.height = parseInt(retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT));
            metadata.duration = parseLong(retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION));
        } catch (Exception e) {
            Slog.w(TAG, "Failed to read video metadata for " + file.getName() + ": " + e.getMessage());
        } finally {
            try {
                retriever.release();
            } catch (Exception ignored) {
            }
        }
        return metadata;
    }

    private static int parseInt(String value) {
        if (TextUtils.isEmpty(value)) {
            return 0;
        }
        try {
            return Integer.parseInt(value);
        } catch (NumberFormatException ignored) {
            return 0;
        }
    }

    private static long parseLong(String value) {
        if (TextUtils.isEmpty(value)) {
            return 0L;
        }
        try {
            return Long.parseLong(value);
        } catch (NumberFormatException ignored) {
            return 0L;
        }
    }

    private static final class MediaMetadata {
        private String mimeType;
        private int width;
        private int height;
        private long duration;
    }

    private static final class RootState {
        private static final RootState EMPTY = new RootState(0L, 0, 0L);

        private final long rootLastModified;
        private final int fileCount;
        private final long fingerprint;

        private RootState(long rootLastModified, int fileCount, long fingerprint) {
            this.rootLastModified = rootLastModified;
            this.fileCount = fileCount;
            this.fingerprint = fingerprint;
        }

        private boolean sameAs(RootState other) {
            return other != null
                    && rootLastModified == other.rootLastModified
                    && fileCount == other.fileCount
                    && fingerprint == other.fingerprint;
        }

        private static RootState compute(int userId, int mediaType, File root) {
            if (root == null || !root.exists() || !isSafeMediaPath(userId, mediaType, root, true)) {
                return EMPTY;
            }
            List<File> mediaFiles = collectMediaFiles(userId, root, mediaType);
            Collections.sort(mediaFiles, new Comparator<File>() {
                @Override
                public int compare(File left, File right) {
                    return left.getAbsolutePath().compareTo(right.getAbsolutePath());
                }
            });
            CRC32 checksum = new CRC32();
            for (File file : mediaFiles) {
                String relativePath;
                try {
                    relativePath = root.getCanonicalFile().toURI()
                            .relativize(file.getCanonicalFile().toURI()).getPath();
                } catch (IOException error) {
                    relativePath = file.getAbsolutePath();
                }
                String signature = relativePath.length() + ":" + relativePath + ":"
                        + file.length() + ":" + file.lastModified() + "\n";
                checksum.update(signature.getBytes(StandardCharsets.UTF_8));
            }
            return new RootState(root.lastModified(), mediaFiles.size(), checksum.getValue());
        }
    }
}
