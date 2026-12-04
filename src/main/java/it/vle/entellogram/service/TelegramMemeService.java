package it.vle.entellogram.service;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.logging.Level;
import java.util.logging.Logger;
import java.util.regex.Pattern;

public final class TelegramMemeService {

    private static final Logger LOGGER = Logger.getLogger(TelegramMemeService.class.getName());
    private static final long DEFAULT_COOLDOWN_SECONDS = 90;

    private final TelegramBotClient telegram;
    private final Path audioDirectory;
    private final List<Meme> memes;
    private final long cooldownNanos;
    private final ConcurrentHashMap<ChatMeme, Long> lastMemeByChat = new ConcurrentHashMap<>();

    public TelegramMemeService(TelegramBotClient telegram, Path memeConfigFile) {
        this.telegram = telegram;
        this.audioDirectory = Path.of(System.getenv().getOrDefault("MEME_AUDIO_DIR", "/audio")).normalize();
        this.memes = loadOptionalMemes(memeConfigFile);
        this.cooldownNanos = readCooldownNanos();
    }

    private List<Meme> loadOptionalMemes(Path file) {
        if (file == null || !Files.isRegularFile(file) || !Files.isReadable(file)) {
            LOGGER.info("Meme triggers are disabled because MEME_TEXT is not a readable file.");
            return List.of();
        }
        try {
            List<Meme> loaded = readMemes(file);
            if (loaded.isEmpty()) {
                LOGGER.warning("Meme triggers are disabled because " + file + " contains no meme entries.");
            }
            return loaded;
        } catch (IOException | IllegalArgumentException exception) {
            LOGGER.log(Level.WARNING, "Meme triggers are disabled because " + file + " could not be loaded.", exception);
            return List.of();
        }
    }

    public boolean handleIfTriggered(String input, long chatId, int sourceMessageId) {
        if (input == null || input.isBlank()) {
            return false;
        }

        Meme meme = memes.stream()
                .filter(candidate -> candidate.triggers().stream()
                        .anyMatch(trigger -> Pattern.compile(
                                "(?<![\\p{L}\\p{N}_()])"
                                        + Pattern.quote(trigger)
                                        + "(?![\\p{L}\\p{N}_()])",
                                Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE
                        ).matcher(input).find()))
                .findFirst()
                .orElse(null);
        if (meme == null) {
            return false;
        }

        sendMeme(meme, chatId, sourceMessageId);
        return true;
    }

    private void sendMeme(Meme meme, long chatId, int sourceMessageId) {
        Path audio = audioDirectory.resolve(meme.filename()).normalize();
        if (!audio.getParent().equals(audioDirectory) || !Files.isRegularFile(audio)) {
            try {
                telegram.sendMessage(chatId, meme.filename() + " not found", sourceMessageId);
            } catch (IOException exception) {
                LOGGER.log(Level.WARNING, "Unable to report missing meme audio " + meme.filename(), exception);
            }
            return;
        }
        if (!acquireCooldown(chatId, meme.filename())) {
            return;
        }
        try {
            telegram.sendAudio(chatId, audio, sourceMessageId);
        } catch (IOException exception) {
            LOGGER.log(Level.WARNING, "Unable to send meme audio " + meme.filename(), exception);
        }
    }

    private boolean acquireCooldown(long chatId, String filename) {
        long now = System.nanoTime();
        ChatMeme key = new ChatMeme(chatId, filename);
        AtomicBoolean acquired = new AtomicBoolean();
        lastMemeByChat.compute(key, (ignored, previous) -> {
            if (previous == null || now - previous >= cooldownNanos) {
                acquired.set(true);
                return now;
            }
            return previous;
        });
        return acquired.get();
    }

    private List<Meme> readMemes(Path file) throws IOException {
        List<Meme> entries = new ArrayList<>();
        int lineNumber = 0;
        for (String rawLine : Files.readAllLines(file, StandardCharsets.UTF_8)) {
            lineNumber++;
            String line = rawLine.trim();
            if (line.isEmpty() || line.startsWith("#")) {
                continue;
            }
            int separator = line.indexOf('|');
            if (separator <= 0 || separator == line.length() - 1) {
                throw new IllegalArgumentException("Expected filename|trigger,trigger on line "
                        + lineNumber + " of " + file);
            }
            String filename = line.substring(0, separator).trim();
            List<String> triggers = Arrays.stream(line.substring(separator + 1).split(","))
                    .map(String::trim)
                    .map(trigger -> trigger.toLowerCase(Locale.ROOT))
                    .filter(trigger -> !trigger.isEmpty())
                    .toList();
            if (filename.isEmpty() || filename.contains("/") || filename.contains("\\")
                    || !filename.toLowerCase(Locale.ROOT).endsWith(".opus") || triggers.isEmpty()) {
                throw new IllegalArgumentException("Invalid meme entry on line " + lineNumber + " of " + file);
            }
            entries.add(new Meme(filename, triggers));
        }
        return List.copyOf(entries);
    }

    private long readCooldownNanos() {
        String configured = System.getenv("MEME_COOLDOWN");
        double seconds = configured == null || configured.isBlank()
                ? DEFAULT_COOLDOWN_SECONDS
                : Double.parseDouble(configured);
        if (!Double.isFinite(seconds) || seconds < 0) {
            throw new IllegalArgumentException("MEME_COOLDOWN must be a non-negative number of seconds");
        }
        return (long) (seconds * 1_000_000_000L);
    }

    private record Meme(String filename, List<String> triggers) {
    }

    private record ChatMeme(long chatId, String filename) {
    }
}
