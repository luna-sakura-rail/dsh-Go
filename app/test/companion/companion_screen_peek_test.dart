// Verifies manual 「瞄眼屏幕」 (`companionScreenPeek`) end-to-end across the
// overlay MethodChannel, CompanionAlwaysOnOwner, CompanionScreenObserver, and
// CompanionAgentScreenClassifier in OCR saver mode and blocked-page failure paths.
import 'dart:async';
import 'dart:convert';
import 'dart:io';

import 'package:dsh_app/companion/companion_agent.dart';
import 'package:dsh_app/companion/companion_always_on.dart';
import 'package:dsh_app/companion/companion_float.dart';
import 'package:dsh_app/companion/companion_initiative.dart';
import 'package:dsh_app/companion/companion_initiative_owner.dart';
import 'package:dsh_app/companion/companion_local.dart';
import 'package:dsh_app/companion/companion_memory.dart';
import 'package:dsh_app/companion/companion_memory_worker.dart';
import 'package:dsh_app/companion/companion_pack.dart';
import 'package:dsh_app/companion/companion_residency.dart';
import 'package:dsh_app/companion/companion_state.dart';
import 'package:dsh_app/companion/companion_voice.dart';
import 'package:dsh_app/pets/overlay_channel.dart';
import 'package:dsh_app/speech/speech_settings.dart';
import 'package:dsh_app/state/connection_state.dart';
import 'package:dsh_app/state/hosts_state.dart';
import 'package:dsh_client/dsh_client.dart';
import 'package:flutter/services.dart';
import 'package:flutter_riverpod/flutter_riverpod.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:http/http.dart' as http;
import 'package:http/testing.dart';
import 'package:shared_preferences/shared_preferences.dart';
import 'package:sqlite3/sqlite3.dart';

const _peekQuip = '这帖子把评论区全整乐了，真会整活。';
final _nowMs = DateTime.utc(2026, 12, 7, 16, 0, 0).millisecondsSinceEpoch;

class _LocalHost extends ActiveHostController {
  @override
  HostRef build() => HostRef.local;
}

class _ShownPetOverlay extends PetOverlayController {
  @override
  PetOverlayStatus build() => const PetOverlayStatus(showing: true);
}

class _TestPack extends CompanionPackStore {
  _TestPack(super.root);
  @override
  Future<({CompanionCharacter character, String? key})> characterIdentity() async =>
      (character: const CompanionCharacter(name: '星喵'), key: 'peek-test-character');
}

http.Response _classifierReply(String jsonLine) {
  final events = [
    {
      'type': 'message_start',
      'message': {
        'id': 'peek-classify-1',
        'role': 'assistant',
        'content': [],
        'usage': {'input_tokens': 16, 'output_tokens': 0},
      },
    },
    {
      'type': 'content_block_start',
      'index': 0,
      'content_block': {'type': 'text', 'text': ''},
    },
    {
      'type': 'content_block_delta',
      'index': 0,
      'delta': {'type': 'text_delta', 'text': jsonLine},
    },
    {'type': 'content_block_stop', 'index': 0},
    {
      'type': 'message_delta',
      'delta': {'stop_reason': 'end_turn'},
      'usage': {'input_tokens': 16, 'output_tokens': 24},
    },
    {'type': 'message_stop'},
  ];
  return http.Response.bytes(
    utf8.encode([for (final event in events) 'event: ${event['type']}\ndata: ${jsonEncode(event)}\n\n'].join()),
    200,
    headers: {'content-type': 'text/event-stream; charset=utf-8'},
  );
}

void main() {
  TestWidgetsFlutterBinding.ensureInitialized();

  test('companionScreenPeek forces OCR-saver peek even when continuous watch is off', () async {
    SharedPreferences.setMockInitialValues({});
    final root = await Directory.systemTemp.createTemp('dsh-peek-test-');
    final messenger = TestDefaultBinaryMessengerBinding.instance.defaultBinaryMessenger;
    const overlayChannel = MethodChannel('dsh/pet_overlay');
    const phoneChannel = MethodChannel('dsh/phone');
    const screenEvents = MethodChannel('dsh/companion_screen/state');
    const voiceChannel = MethodChannel('dsh/companion_voice');
    const widgetChannel = MethodChannel('dsh/companion_widget');
    const remindersChannel = MethodChannel('dsh/companion_reminders');

    final database = sqlite3.openInMemory();
    final memory = CompanionMemoryOwner(
      CompanionMemoryStore(database, nowMilliseconds: () => _nowMs),
      CompanionLocal.at(root, nowMilliseconds: () => _nowMs),
      nowMilliseconds: () => _nowMs,
    );
    final displayed = <String>[];
    final sampleCalls = <Map<Object?, Object?>>[];
    final finishOutcomes = <String>[];
    var residentActive = false;

    messenger.setMockMethodCallHandler(overlayChannel, (call) async {
      if (call.method == 'companionLine') {
        displayed.add((call.arguments! as Map)['text']! as String);
        return true;
      }
      if (call.method == 'status') {
        return {'showing': true, 'interactive': true, 'companionLineVisible': false};
      }
      return null;
    });
    messenger.setMockMethodCallHandler(voiceChannel, (_) async => true);
    messenger.setMockMethodCallHandler(widgetChannel, (_) async => true);
    messenger.setMockMethodCallHandler(screenEvents, (_) async => null);
    messenger.setMockMethodCallHandler(CompanionResidency.channel, (_) async => {'enabled': false, 'epoch': 0});
    messenger.setMockMethodCallHandler(remindersChannel, (call) async {
      if (call.method == 'clock') return {'utcMs': _nowMs, 'zoneId': 'Asia/Shanghai', 'offsetSeconds': 28800};
      if (call.method == 'capabilities') return {'executorId': 'peek-phone'};
      return null;
    });
    messenger.setMockMethodCallHandler(phoneChannel, (call) async {
      final args = call.arguments as Map?;
      if (call.method == 'companionScreenState') {
        final op = args?['op'];
        if (op == 'cost') return null;
        if (op == 'resident') residentActive = args?['active'] == true;
        if (op == 'finish') {
          finishOutcomes.add(args?['outcome'] as String? ?? '');
          return {'enabled': false, 'resident_active': residentActive, 'generation': 1, 'finished': true};
        }
        return {
          'enabled': false,
          'resident_active': residentActive,
          'vision_enabled': false,
          'frequency': 'normal',
          'generation': 1,
        };
      }
      if (call.method == 'companionScreenSample') {
        if (args?['validate'] != null) return {'status': 'valid'};
        sampleCalls.add(Map<Object?, Object?>.from(args ?? const {}));
        return {
          'status': 'observed',
          'sample_id': 'peek-sample-1',
          'observed_at_ms': _nowMs,
          'package_name': 'com.xiaoheihe.app',
          'app_label': '小黑盒',
          'window_title': '家里的AI日常一则',
          'capture_method': 'ocr',
          'text': '评论区全都在复读，太乐了',
          'busy': false,
        };
      }
      return null;
    });

    final voice = CompanionVoice(voiceChannel);
    final speaker = CompanionSpeaker(voice, () => MockClient((_) async => http.Response('', 200)), () async => root);
    final background = CompanionLightMemoryTransport(apiKey: () => '');
    final provider = Provider<({CompanionAgent agent, CompanionAlwaysOnOwner owner})>((ref) {
      final agent = CompanionAgent(
        ref: ref,
        memoryTransport: () => background,
        host: () => null,
        apiKey: () => 'test-peek-key',
        client: () => MockClient((_) async => _classifierReply(jsonEncode({
          'scene': 'reading',
          'mood': 'playful',
          'salience': 0.9,
          'busy': false,
          'quip': _peekQuip,
          'saw': '家里的AI日常一则',
          'emotion': 'happy',
        }))),
      );
      final owner = CompanionAlwaysOnOwner(ref, agent, ref.read(companionResidencyProvider.notifier));
      ref.onDispose(owner.close);
      ref.onDispose(agent.dispose);
      return (agent: agent, owner: owner);
    });

    final container = ProviderContainer(
      overrides: [
        activeHostProvider.overrideWith(_LocalHost.new),
        activeConnectionProvider.overrideWithValue(const AsyncData<HostConnection?>(null)),
        companionFloatStoreProvider.overrideWithValue(() async => _TestPack(root)),
        companionMemoryOwnerProvider(root.absolute.path).overrideWith((_) => memory),
        companionSpeakerProvider.overrideWithValue(speaker),
        companionEffectiveVoiceProvider.overrideWithValue(null),
        petOverlayProvider.overrideWith(_ShownPetOverlay.new),
        companionInitiativeClockProvider.overrideWithValue(
          () => CompanionInitiativeClock(wallMs: _nowMs, monoMs: 1000, offsetMinutes: 480),
        ),
      ],
    );

    final keep = container.listen(provider, (_, _) {});
    try {
      final resident = container.read(provider);
      await container.read(companionModeProvider.notifier).choose(CompanionMode.light);
      resident.owner.synchronize(const CompanionAlwaysOnStatus(enabled: true, running: true, epoch: 1));
      expect(await resident.owner.submit(''), isFalse);
      await resident.owner.screen.refresh();
      expect(resident.owner.active, isTrue);

      final reply = Completer<Object?>();
      await messenger.handlePlatformMessage(
        overlayChannel.name,
        overlayChannel.codec.encodeMethodCall(const MethodCall('companionScreenPeek')),
        (data) => reply.complete(data == null ? null : overlayChannel.codec.decodeEnvelope(data)),
      );
      final result = (await reply.future.timeout(const Duration(seconds: 5)))! as Map;
      expect(result['ok'], isTrue);
      expect(result['mode'], 'ocr');
      expect(result['emotion'], 'happy');
      expect(sampleCalls, hasLength(1));
      expect(sampleCalls.single['force'], isTrue);
      expect(sampleCalls.single['image'], isFalse);
      expect(displayed, [_peekQuip]);
      expect(finishOutcomes, ['shown']);
    } finally {
      keep.close();
      container.dispose();
      speaker.dispose();
      voice.dispose();
      memory.dispose();
      for (final ch in [overlayChannel, phoneChannel, screenEvents, voiceChannel, widgetChannel, remindersChannel, CompanionResidency.channel]) {
        messenger.setMockMethodCallHandler(ch, null);
      }
      if (root.existsSync()) root.deleteSync(recursive: true);
    }
  });

  test('companionScreenPeek surfaces protected screen reason cleanly', () async {
    SharedPreferences.setMockInitialValues({});
    final root = await Directory.systemTemp.createTemp('dsh-peek-protected-');
    final messenger = TestDefaultBinaryMessengerBinding.instance.defaultBinaryMessenger;
    const overlayChannel = MethodChannel('dsh/pet_overlay');
    const phoneChannel = MethodChannel('dsh/phone');
    const screenEvents = MethodChannel('dsh/companion_screen/state');
    const voiceChannel = MethodChannel('dsh/companion_voice');
    const widgetChannel = MethodChannel('dsh/companion_widget');
    const remindersChannel = MethodChannel('dsh/companion_reminders');

    final database = sqlite3.openInMemory();
    final memory = CompanionMemoryOwner(
      CompanionMemoryStore(database, nowMilliseconds: () => _nowMs),
      CompanionLocal.at(root, nowMilliseconds: () => _nowMs),
      nowMilliseconds: () => _nowMs,
    );
    var residentActive = false;

    messenger.setMockMethodCallHandler(overlayChannel, (call) async {
      if (call.method == 'status') return {'showing': true, 'interactive': true};
      return null;
    });
    messenger.setMockMethodCallHandler(voiceChannel, (_) async => true);
    messenger.setMockMethodCallHandler(widgetChannel, (_) async => true);
    messenger.setMockMethodCallHandler(screenEvents, (_) async => null);
    messenger.setMockMethodCallHandler(CompanionResidency.channel, (_) async => {'enabled': false, 'epoch': 0});
    messenger.setMockMethodCallHandler(remindersChannel, (call) async {
      if (call.method == 'clock') return {'utcMs': _nowMs, 'zoneId': 'Asia/Shanghai', 'offsetSeconds': 28800};
      if (call.method == 'capabilities') return {'executorId': 'peek-phone'};
      return null;
    });
    messenger.setMockMethodCallHandler(phoneChannel, (call) async {
      final args = call.arguments as Map?;
      if (call.method == 'companionScreenState') {
        if (args?['op'] == 'resident') residentActive = args?['active'] == true;
        return {'enabled': false, 'resident_active': residentActive, 'vision_enabled': false, 'generation': 1};
      }
      if (call.method == 'companionScreenSample') {
        return {'status': 'protected', 'package_name': 'com.bank.app'};
      }
      return null;
    });

    final voice = CompanionVoice(voiceChannel);
    final speaker = CompanionSpeaker(voice, () => MockClient((_) async => http.Response('', 200)), () async => root);
    final background = CompanionLightMemoryTransport(apiKey: () => '');
    final provider = Provider<({CompanionAgent agent, CompanionAlwaysOnOwner owner})>((ref) {
      final agent = CompanionAgent(
        ref: ref,
        memoryTransport: () => background,
        host: () => null,
        apiKey: () => 'test-peek-key',
        client: () => MockClient((_) async => _classifierReply('{}')),
      );
      final owner = CompanionAlwaysOnOwner(ref, agent, ref.read(companionResidencyProvider.notifier));
      ref.onDispose(owner.close);
      ref.onDispose(agent.dispose);
      return (agent: agent, owner: owner);
    });

    final container = ProviderContainer(
      overrides: [
        activeHostProvider.overrideWith(_LocalHost.new),
        activeConnectionProvider.overrideWithValue(const AsyncData<HostConnection?>(null)),
        companionFloatStoreProvider.overrideWithValue(() async => _TestPack(root)),
        companionMemoryOwnerProvider(root.absolute.path).overrideWith((_) => memory),
        companionSpeakerProvider.overrideWithValue(speaker),
        companionEffectiveVoiceProvider.overrideWithValue(null),
        petOverlayProvider.overrideWith(_ShownPetOverlay.new),
        companionInitiativeClockProvider.overrideWithValue(
          () => CompanionInitiativeClock(wallMs: _nowMs, monoMs: 1000, offsetMinutes: 480),
        ),
      ],
    );

    final keep = container.listen(provider, (_, _) {});
    try {
      final resident = container.read(provider);
      await container.read(companionModeProvider.notifier).choose(CompanionMode.light);
      resident.owner.synchronize(const CompanionAlwaysOnStatus(enabled: true, running: true, epoch: 1));
      expect(await resident.owner.submit(''), isFalse);
      await resident.owner.screen.refresh();

      final reply = Completer<Object?>();
      await messenger.handlePlatformMessage(
        overlayChannel.name,
        overlayChannel.codec.encodeMethodCall(const MethodCall('companionScreenPeek')),
        (data) => reply.complete(data == null ? null : overlayChannel.codec.decodeEnvelope(data)),
      );
      final result = (await reply.future.timeout(const Duration(seconds: 5)))! as Map;
      expect(result['ok'], isFalse);
      expect(result['reason'], 'protected');
    } finally {
      keep.close();
      container.dispose();
      speaker.dispose();
      voice.dispose();
      memory.dispose();
      for (final ch in [overlayChannel, phoneChannel, screenEvents, voiceChannel, widgetChannel, remindersChannel, CompanionResidency.channel]) {
        messenger.setMockMethodCallHandler(ch, null);
      }
      if (root.existsSync()) root.deleteSync(recursive: true);
    }
  });
}
