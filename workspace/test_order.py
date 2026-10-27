import unittest

from order import calculate_total


class OrderTest(unittest.TestCase):
    # проверяет правильный расчёт итоговой суммы заказа при скидке в десять процентов.
    def test_discount(self) -> None:
        self.assertEqual(calculate_total([100, 50], 10), 135)

    # проверяет ошибку при скидке за пределами диапазона от нуля до ста.
    def test_invalid_discount(self) -> None:
        for value in (-1, 101):
            with self.assertRaises(ValueError):
                calculate_total([100], value)
