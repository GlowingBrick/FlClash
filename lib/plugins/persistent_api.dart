import 'dart:async';
import 'dart:convert';
import 'dart:io';

import 'package:fl_clash/enum/enum.dart';

typedef PersistentTrafficSample = ({int up, int down, int upTotal, int downTotal});

class PersistentApi {
  static const controllerAddr = '127.0.0.1:19090';
  static const _baseUrl = 'http://$controllerAddr';

  static HttpClient _directClient() {
    final client = HttpClient()
      ..connectionTimeout = const Duration(seconds: 2);
    client.findProxy = (_) => 'DIRECT';
    return client;
  }

  static Future<bool> selectProxy(
    String groupName,
    String proxyName, {
    required String secret,
  }) async {
    final encodedGroup = Uri.encodeComponent(groupName);
    final uri = Uri.parse('$_baseUrl/proxies/$encodedGroup');
    final client = _directClient();
    try {
      final req = await client.openUrl('PUT', uri);
      if (secret.isNotEmpty) {
        req.headers.set('Authorization', 'Bearer $secret');
      }
      req.headers.contentType = ContentType.json;
      req.write(json.encode({'name': proxyName}));
      final resp = await req.close().timeout(const Duration(seconds: 3));
      await resp.drain<void>();
      return resp.statusCode >= 200 && resp.statusCode < 300;
    } catch (_) {
      return false;
    } finally {
      client.close(force: true);
    }
  }

  static Future<bool> setMode(Mode mode, {required String secret}) async {
    final uri = Uri.parse('$_baseUrl/configs');
    final client = _directClient();
    try {
      final req = await client.openUrl('PATCH', uri);
      if (secret.isNotEmpty) {
        req.headers.set('Authorization', 'Bearer $secret');
      }
      req.headers.contentType = ContentType.json;
      req.write(json.encode({'mode': mode.name}));
      final resp = await req.close().timeout(const Duration(seconds: 3));
      await resp.drain<void>();
      return resp.statusCode >= 200 && resp.statusCode < 300;
    } catch (_) {
      return false;
    } finally {
      client.close(force: true);
    }
  }

  static Future<void> closeConnections({required String secret}) async {
    final uri = Uri.parse('$_baseUrl/connections');
    final client = _directClient();
    try {
      final req = await client.openUrl('DELETE', uri);
      if (secret.isNotEmpty) {
        req.headers.set('Authorization', 'Bearer $secret');
      }
      final resp = await req.close().timeout(const Duration(seconds: 3));
      await resp.drain<void>();
    } catch (_) {
    } finally {
      client.close(force: true);
    }
  }

  static Stream<PersistentTrafficSample> watchTraffic({
    required String secret,
  }) async* {
    final client = _directClient();
    try {
      final req = await client.getUrl(Uri.parse('$_baseUrl/traffic'));
      if (secret.isNotEmpty) {
        req.headers.set('Authorization', 'Bearer $secret');
      }
      final resp = await req.close().timeout(const Duration(seconds: 3));
      if (resp.statusCode != 200) {
        return;
      }
      await for (final line
          in resp.transform(utf8.decoder).transform(const LineSplitter())) {
        final trimmed = line.trim();
        if (trimmed.isEmpty) {
          continue;
        }
        final decoded = json.decode(trimmed);
        if (decoded is Map<String, dynamic>) {
          yield (
            up: (decoded['up'] as num?)?.toInt() ?? 0,
            down: (decoded['down'] as num?)?.toInt() ?? 0,
            upTotal: (decoded['upTotal'] as num?)?.toInt() ?? 0,
            downTotal: (decoded['downTotal'] as num?)?.toInt() ?? 0,
          );
        }
      }
    } finally {
      client.close(force: true);
    }
  }
}
