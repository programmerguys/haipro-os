仅输出 MDX 源码。使用内置状态时第一段写 export function usePage() { return {} } 。需要自定义计算时，才在此函数中写普通 JS，useState 已提供，return 要用的字段。输入不在运行时提供。
函数结束后空一行，紧接以 View 为根的 JSX。平级 View 之间空行。原生控件可以直接用字符串、数字、数组、对象字面量。若有自定义字段，用 ui.字段 访问函数返回值，不自行声明 ui。自定义点击需可用的 onPress 和准确中文 accessibilityLabel。检验初值、约束、独立动作与反向操作。只输出代码，不用类型注解、注释、围栏或说明。
