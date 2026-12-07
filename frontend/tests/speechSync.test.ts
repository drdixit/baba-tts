import assert from 'node:assert/strict';
import test from 'node:test';
import {
  buildDisplayTokens,
  isAuthorSpeakingAtTime,
  splitSpeechBoundaries,
} from '../src/shared/speechSync.ts';
import type { WordBoundary } from '../src/shared/types.ts';

test('splits @baba says message cleanly and keeps username highlighted until says finishes', () => {
  const boundaries: WordBoundary[] = [
    { text: '@', audioOffset: 0.04, duration: 0.1, textOffset: 0 },
    { text: 'baba', audioOffset: 0.14, duration: 0.28, textOffset: 1 },
    { text: 'says', audioOffset: 0.48, duration: 0.24, textOffset: 6 },
    { text: 'hello', audioOffset: 0.76, duration: 0.3, textOffset: 11 },
    { text: 'chat', audioOffset: 1.08, duration: 0.35, textOffset: 17 },
  ];

  const { authorBoundaries, messageBoundaries, isDirectSpeech, isPureEmoji } =
    splitSpeechBoundaries('@baba', 'hello chat', boundaries);

  assert.equal(isDirectSpeech, false);
  assert.equal(isPureEmoji, false);
  assert.deepEqual(
    authorBoundaries.map((b) => b.text),
    ['@', 'baba', 'says'],
  );
  assert.deepEqual(
    messageBoundaries.map((b) => b.text),
    ['hello', 'chat'],
  );

  // Highlighted continuously from t=0 through the gap between @baba and says until hello begins
  assert.equal(isAuthorSpeakingAtTime('speaking', 0, authorBoundaries, messageBoundaries), true);
  assert.equal(isAuthorSpeakingAtTime('speaking', 0.44, authorBoundaries, messageBoundaries), true);
  assert.equal(isAuthorSpeakingAtTime('speaking', 0.72, authorBoundaries, messageBoundaries), true);
  assert.equal(isAuthorSpeakingAtTime('speaking', 0.76, authorBoundaries, messageBoundaries), false);
});

test('handles author name containing says and message starting with says', () => {
  const boundaries: WordBoundary[] = [
    { text: 'Simon', audioOffset: 0.05, duration: 0.2, textOffset: 0 },
    { text: 'Says', audioOffset: 0.26, duration: 0.2, textOffset: 6 },
    { text: 'says', audioOffset: 0.5, duration: 0.2, textOffset: 11 },
    { text: 'says', audioOffset: 0.75, duration: 0.25, textOffset: 16 },
    { text: 'hello', audioOffset: 1.02, duration: 0.3, textOffset: 21 },
  ];

  const { authorBoundaries, messageBoundaries } = splitSpeechBoundaries(
    'Simon Says',
    'says hello',
    boundaries,
  );

  assert.deepEqual(
    authorBoundaries.map((b) => b.text),
    ['Simon', 'Says', 'says'],
  );
  assert.deepEqual(
    messageBoundaries.map((b) => b.text),
    ['says', 'hello'],
  );
});

test('does not mis-split single-word symbol username containing says when offsets are absent', () => {
  const boundaries: WordBoundary[] = [
    { text: 'Mrs', audioOffset: 0.05, duration: 0.2 },
    { text: '.', audioOffset: 0.25, duration: 0.05 },
    { text: 'Says', audioOffset: 0.3, duration: 0.2 },
    { text: 'says', audioOffset: 0.55, duration: 0.2 },
    { text: 'hello', audioOffset: 0.8, duration: 0.3 },
  ];

  const { authorBoundaries, messageBoundaries } = splitSpeechBoundaries(
    'Mrs.Says',
    'hello',
    boundaries,
  );

  assert.deepEqual(
    authorBoundaries.map((b) => b.text),
    ['Mrs', '.', 'Says', 'says'],
  );
  assert.deepEqual(
    messageBoundaries.map((b) => b.text),
    ['hello'],
  );
});

test('does not let offset-blind fallback match message body says when prefix says is missing', () => {
  const boundaries: WordBoundary[] = [
    { text: 'Alice', audioOffset: 0.05, duration: 0.25 },
    { text: 'he', audioOffset: 0.4, duration: 0.2 },
    { text: 'says', audioOffset: 0.65, duration: 0.2 },
    { text: 'hi', audioOffset: 0.9, duration: 0.2 },
  ];

  const { authorBoundaries, messageBoundaries } = splitSpeechBoundaries(
    'Alice',
    'he says hi',
    boundaries,
  );

  assert.deepEqual(
    authorBoundaries.map((b) => b.text),
    ['Alice'],
  );
  assert.deepEqual(
    messageBoundaries.map((b) => b.text),
    ['he', 'says', 'hi'],
  );
});

test('skips trailing punctuation in author name before separator says when offsets are absent', () => {
  const boundaries: WordBoundary[] = [
    { text: 'baba', audioOffset: 0.05, duration: 0.25 },
    { text: '!', audioOffset: 0.3, duration: 0.05 },
    { text: 'says', audioOffset: 0.4, duration: 0.2 },
    { text: 'hello', audioOffset: 0.65, duration: 0.3 },
  ];

  const { authorBoundaries, messageBoundaries } = splitSpeechBoundaries(
    'baba!',
    'hello',
    boundaries,
  );

  assert.deepEqual(
    authorBoundaries.map((b) => b.text),
    ['baba', '!', 'says'],
  );
  assert.deepEqual(
    messageBoundaries.map((b) => b.text),
    ['hello'],
  );
});

test('handles emoji username with UTF-16 offsets consistently', () => {
  const author = '🔥🔥🔥🔥 Says';
  // UTF-16 length: 4*2 + 1 + 4 = 13, prefix "🔥🔥🔥🔥 Says says " = 19
  const boundaries: WordBoundary[] = [
    { text: '🔥🔥🔥🔥', audioOffset: 0.05, duration: 0.3, textOffset: 0 },
    { text: 'Says', audioOffset: 0.38, duration: 0.2, textOffset: 9 },
    { text: 'says', audioOffset: 0.62, duration: 0.2, textOffset: 14 },
    { text: 'hi', audioOffset: 0.86, duration: 0.25, textOffset: 19 },
  ];

  const { authorBoundaries, messageBoundaries } = splitSpeechBoundaries(
    author,
    'hi',
    boundaries,
  );

  assert.deepEqual(
    authorBoundaries.map((b) => b.text),
    ['🔥🔥🔥🔥', 'Says', 'says'],
  );
  assert.deepEqual(
    messageBoundaries.map((b) => b.text),
    ['hi'],
  );
});

test('falls back cleanly when textOffset is unnormalized SSML offset', () => {
  const boundaries: WordBoundary[] = [
    { text: '@baba', audioOffset: 0.05, duration: 0.3, textOffset: 185 },
    { text: 'says', audioOffset: 0.4, duration: 0.25, textOffset: 191 },
    { text: 'some', audioOffset: 0.7, duration: 0.25, textOffset: 196 },
    { text: 'message', audioOffset: 0.98, duration: 0.35, textOffset: 201 },
  ];

  const { authorBoundaries, messageBoundaries } = splitSpeechBoundaries(
    '@baba',
    'some message',
    boundaries,
  );

  assert.deepEqual(
    authorBoundaries.map((b) => b.text),
    ['@baba', 'says'],
  );
  assert.deepEqual(
    messageBoundaries.map((b) => b.text),
    ['some', 'message'],
  );

  const tokens = buildDisplayTokens('some message', false, messageBoundaries);
  assert.deepEqual(
    tokens.map((t) => t.text),
    ['some', 'message'],
  );
});

test('shortcode-only and pure-emoji messages highlight author through sent emojis without leaking', () => {
  const boundaries: WordBoundary[] = [
    { text: 'Says', audioOffset: 0.05, duration: 0.25, textOffset: 0 },
    { text: 'sent', audioOffset: 0.32, duration: 0.2, textOffset: 5 },
    { text: 'emojis', audioOffset: 0.55, duration: 0.3, textOffset: 10 },
  ];

  for (const text of [':smile:', ':café:', '🔥❤️']) {
    const { authorBoundaries, messageBoundaries, isPureEmoji } = splitSpeechBoundaries(
      'Says',
      text,
      boundaries,
    );

    assert.equal(isPureEmoji, true);
    assert.equal(authorBoundaries.length, 3);
    assert.equal(messageBoundaries.length, 0);
    assert.equal(isAuthorSpeakingAtTime('speaking', 0.65, authorBoundaries, messageBoundaries), true);
    assert.equal(isAuthorSpeakingAtTime('speaking', 0.9, authorBoundaries, messageBoundaries), false);
  }
});

test('preserves combining marks and avoids 1-char substring desync in buildDisplayTokens', () => {
  const messageBoundaries: WordBoundary[] = [
    { text: 'नमस्ते', audioOffset: 0.7, duration: 0.3 },
    { text: 'world', audioOffset: 1.05, duration: 0.3 },
  ];
  const tokens = buildDisplayTokens(':a: नमस्ते 🔥 world', false, messageBoundaries);
  assert.equal(tokens[0].word, undefined);
  assert.equal(tokens[1].word?.text, 'नमस्ते');
  assert.equal(tokens[1].anchorIndex, 0);
  assert.equal(tokens[2].isEmoji, true);
  assert.equal(tokens[2].anchorIndex, 0);
  assert.equal(tokens[3].word?.text, 'world');
  assert.equal(tokens[3].anchorIndex, 1);

  // Combining marks keep distinct words from matching when matras differ (e.g. कि vs की)
  const hindiBoundaries: WordBoundary[] = [
    { text: 'की', audioOffset: 0.7, duration: 0.25 },
  ];
  const hindiTokens = buildDisplayTokens('कि की', false, hindiBoundaries);
  assert.equal(hindiTokens[0].word, undefined);
  assert.equal(hindiTokens[1].word?.text, 'की');

  // Shortcode tokens do not steal matching spoken words from messageBoundaries
  const shortcodeBoundaries: WordBoundary[] = [
    { text: 'hello', audioOffset: 0.7, duration: 0.25 },
    { text: 'world', audioOffset: 1.0, duration: 0.25 },
  ];
  const shortcodeTokens = buildDisplayTokens(':world: hello world', false, shortcodeBoundaries);
  assert.equal(shortcodeTokens[0].word, undefined);
  assert.equal(shortcodeTokens[0].isEmoji, true);
  assert.equal(shortcodeTokens[1].word?.text, 'hello');
  assert.equal(shortcodeTokens[2].word?.text, 'world');
});

test('BABA direct speech does not highlight author or strip words', () => {
  const boundaries: WordBoundary[] = [
    { text: 'Testing', audioOffset: 0.05, duration: 0.3, textOffset: 0 },
    { text: 'direct', audioOffset: 0.38, duration: 0.3, textOffset: 8 },
  ];

  const { authorBoundaries, messageBoundaries, isDirectSpeech } = splitSpeechBoundaries(
    'BABA',
    'Testing direct',
    boundaries,
  );

  assert.equal(isDirectSpeech, true);
  assert.equal(authorBoundaries.length, 0);
  assert.deepEqual(
    messageBoundaries.map((b) => b.text),
    ['Testing', 'direct'],
  );
  assert.equal(isAuthorSpeakingAtTime('speaking', 0.1, authorBoundaries, messageBoundaries), false);
});
