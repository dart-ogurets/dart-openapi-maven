import 'package:pastry_api/api.dart';
import 'package:test/test.dart';

void main() {
  test('a list of anyOf models with a discriminator', () {
    final raw = {
      'owner': 'uni',
      'fruits': [
        {'type': 'apple', 'kind': 'tofu'},
        {'type': 'banana', 'count': 42.0},
      ],
    };
    final basket = FruitBasket.fromJson(raw);

    expect(basket.fruits.first.asMyApple?.kind, 'tofu');
    expect(basket.fruits.last.asMyBanana?.count, 42);
    expect(LocalApiClient.serialize(basket), raw);
  });
}
