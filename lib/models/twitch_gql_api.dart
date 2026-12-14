import 'dart:convert';
import 'dart:io';
import 'dart:math';

import 'package:flutter/foundation.dart';
import 'package:rtchat/models/playback_access_token.dart';

/// Twitch GQL API client for fetching playback access tokens.
///
/// Uses Twitch's web client ID for playback requests.
class TwitchGqlApi {
  TwitchGqlApi({HttpClient? httpClient})
    : _httpClient = httpClient ?? HttpClient();

  final HttpClient _httpClient;

  static const String _endpoint = 'https://gql.twitch.tv/gql';

  static const String twitchGqlClientId = 'kimne78kx3ncx6brgo4mv6wki5h1ko';

  static const playbackUserAgent =
      'Mozilla/5.0 (Windows NT 10.0; Win64; x64) '
      'AppleWebKit/537.36 (KHTML, like Gecko) '
      'Chrome/140.0.0.0 Safari/537.36';

  /// Headers for native HLS playback requests.
  static const playbackHttpHeaders = <String, String>{
    'User-Agent': playbackUserAgent,
    'Referer': 'https://player.twitch.tv',
    'Origin': 'https://player.twitch.tv',
  };

  /// Fetches a playback access token for a Twitch channel.
  ///
  /// This uses Twitch's undocumented web GQL playback interface.
  Future<PlaybackAccessToken> getPlaybackAccessToken({
    required String login,
  }) async {
    if (login.trim().isEmpty) {
      throw ArgumentError.value(login, 'login', 'Cannot be empty');
    }

    final headers = <String, String>{
      'Client-ID': twitchGqlClientId,
      'User-Agent': playbackUserAgent,
      'Content-Type': 'application/json',
    };

    final variables = {
      'isLive': true,
      'login': login.toLowerCase(),
      'isVod': false,
      'vodID': '',
      'playerType': 'site',
    };

    final response = await _query({
      'operationName': 'PlaybackAccessToken',
      'extensions': {
        'persistedQuery': {
          'version': 1,
          'sha256Hash':
              'ed230aa1e33e07eebb8928504583da78a5173989fadfb1ac94be06a04f3cdbe9',
        },
      },
      'variables': variables,
    }, headers);

    // If Twitch no longer recognizes the persisted query,
    // attempt the inline query as a fallback.
    if (response['errors'] != null && response['data'] == null) {
      debugPrint('Twitch GQL persisted query failed; trying inline query.');

      final fallback = await _query({
  'operationName': 'PlaybackAccessToken_Template',
  'query': r'''
    query PlaybackAccessToken_Template(
      $login: String!,
      $isLive: Boolean!,
      $vodID: ID!,
      $isVod: Boolean!,
      $playerType: String!
    ) {
      streamPlaybackAccessToken(
        channelName: $login,
        params: {
          platform: "web",
          playerBackend: "mediaplayer",
          playerType: $playerType
        }
      ) @include(if: $isLive) {
        value
        signature
      }

      videoPlaybackAccessToken(
        id: $vodID,
        params: {
          platform: "web",
          playerBackend: "mediaplayer",
          playerType: $playerType
        }
      ) @include(if: $isVod) {
        value
        signature
      }
    }
  ''',
  'variables': {
    'login': login.toLowerCase(),
    'isLive': true,
    'vodID': '',
    'isVod': false,
    'playerType': 'site',
  },
}, headers);

      debugPrint(
  'Twitch GQL FULL FALLBACK RESPONSE: '
  '${const JsonEncoder.withIndent('  ').convert(fallback)}',
);

      // return PlaybackAccessToken.fromGqlResponse(fallback);
      debugPrint(
  'Twitch GQL fallback response received. '
  'Has data: ${fallback['data'] != null}, '
  'Has errors: ${fallback['errors'] != null}',
);

try {
  final token = PlaybackAccessToken.fromGqlResponse(fallback);
// dev data
  final data = fallback['data'];

debugPrint('Twitch GQL response data type: ${data.runtimeType}');

if (data is Map<String, dynamic>) {
  debugPrint('Twitch GQL data keys: ${data.keys.toList()}');

  final playbackToken = data['streamPlaybackAccessToken'];

  debugPrint(
    'Twitch playback token field type: ${playbackToken.runtimeType}',
  );

  debugPrint(
    'Twitch playback token is null: ${playbackToken == null}',
  );
}

  debugPrint('Twitch playback access token successfully retrieved.');

  return token;
} catch (e, st) {
  debugPrint('Twitch GQL fallback failed: $e');
  debugPrintStack(stackTrace: st);
  rethrow;
}
    }

    return PlaybackAccessToken.fromGqlResponse(response);
  }

  Future<Map<String, dynamic>> _query(
    Map<String, dynamic> body,
    Map<String, String> headers,
  ) async {
    final request = await _httpClient.postUrl(Uri.parse(_endpoint));

    headers.forEach(request.headers.set);

    request.write(jsonEncode(body));

    final httpResponse = await request.close();

    final responseBody = await httpResponse.transform(utf8.decoder).join();

    if (httpResponse.statusCode != HttpStatus.ok) {
      throw HttpException(
        'Twitch GQL returned HTTP ${httpResponse.statusCode}',
        uri: Uri.parse(_endpoint),
      );
    }

    final decoded = jsonDecode(responseBody);

    if (decoded is! Map<String, dynamic>) {
      throw const FormatException('Invalid Twitch GQL response.');
    }

    return decoded;
  }

  /// Builds the HLS playlist URL for a Twitch channel.
  String buildHlsUrl({
    required String login,
    required PlaybackAccessToken token,
  }) {
    final random = Random().nextInt(999999);

    final encodedToken = Uri.encodeComponent(token.value);

    return 'https://usher.ttvnw.net/api/v2/channel/hls/'
        '${Uri.encodeComponent(login.toLowerCase())}.m3u8'
        '?sig=${Uri.encodeQueryComponent(token.signature)}'
        '&token=$encodedToken'
        '&allow_source=true'
        '&allow_audio_only=true'
        '&fast_bread=true'
        '&supported_codecs=av1,h265,h264'
        '&reassignments_supported=true'
        '&platform=web'
        '&player_backend=mediaplayer'
        '&play_session_id=${_randomSessionId()}'
        '&playlist_include_framerate=true'
        '&p=$random';
  }

  /// Generates a 32-character hexadecimal playback session ID.
  String _randomSessionId() {
    final random = Random.secure();
    final buffer = StringBuffer();

    for (var i = 0; i < 32; i++) {
      buffer.write(random.nextInt(16).toRadixString(16));
    }

    return buffer.toString();
  }

  /// Releases the HTTP client.
  void dispose() {
    _httpClient.close(force: true);
  }
}
