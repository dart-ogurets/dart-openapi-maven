import 'package:pastry_api/api.dart';
import 'package:test/test.dart';

void main() {
  test('values are dynamic', () {
    final pastry = Pastry(
      name: 'kwong pastry',
      strict: 'char-siu',
      value: true,
      config: ['fiona'],
      wrapped: 7,
      inline: 'orm',
      values: [1, 'tofu', null],
      stricts: ['ling'],
      uniqueStricts: {'orm'},
      byName: {'a': 'b'},
    );
    final bool value = pastry.value;
    final int wrapped = pastry.wrapped;
    final String inline = pastry.inline;
    final List<dynamic> values = pastry.values;

    expect([value, wrapped, inline], [true, 7, 'orm']);
    expect(values, [1, 'tofu', null]);

    final json = LocalApiClient.serialize(pastry);
    expect(json['value'], true);
    expect(json['preset'], 'tofu');
    expect(json['byName'], {'a': 'b'});
    expect(LocalApiClient.serialize(Pastry.fromJson(json)), json);
  });
}
