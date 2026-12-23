namespace shop {
template <typename T> struct Box { T v; __attribute__((always_inline)) T scaled(T k) const { return v * k + 1; } };
class Cart {
 public:
  __attribute__((noinline)) int buy(int q);
  __attribute__((always_inline)) int tax(int x) { Box<int> b{x}; if (x > 3) { int z = b.scaled(x); return z + 2; } return b.scaled(7); }
  __attribute__((noinline)) static long total(long a, long b);
};
int Cart::buy(int q) { int s = 0; for (int i = 0; i < q; i++) { s += tax(i); } return s; }
long Cart::total(long a, long b) { return a * b ^ (a + 3); }
}
extern "C" __attribute__((noinline)) int entry(int q) { shop::Cart c; return c.buy(q) + (int)shop::Cart::total(q, 3); }
extern "C" int main(int a, char **b) { return entry(a) + entry(a * 2); }
