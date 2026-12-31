/*
 * Copyright (c) 2016 James Ahlborn
 * Copyright (c) 2024 Markus Spann
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package io.github.spannm.jackcess.impl.expr;

import static org.assertj.core.api.SoftAssertions.assertSoftly;

import io.github.spannm.jackcess.DataType;
import io.github.spannm.jackcess.expr.EvalContext;
import io.github.spannm.jackcess.expr.Expression;
import io.github.spannm.jackcess.expr.FunctionLookup;
import io.github.spannm.jackcess.expr.Identifier;
import io.github.spannm.jackcess.expr.NumericConfig;
import io.github.spannm.jackcess.expr.ParseException;
import io.github.spannm.jackcess.expr.TemporalConfig;
import io.github.spannm.jackcess.expr.Value;
import io.github.spannm.jackcess.impl.BaseEvalContext;
import io.github.spannm.jackcess.test.AbstractBaseTest;
import io.github.spannm.jackcess.test.converter.CsvToLocalDateTime;
import io.github.spannm.jackcess.test.source.IntMatrixSource;
import io.github.spannm.jackcess.test.source.IntRangeSource;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.converter.ConvertWith;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.math.BigDecimal;
import java.text.DecimalFormat;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;

final class ExpressionatorTest extends AbstractBaseTest {

    static double[] getDoublesTestData() {
        return new double[] {
            -10.3d, -9.0d, -8.234d, -7.11111d, -6.99999d, -5.5d, -4.0d, -3.4159265d, -2.84d, -1.0000002d, -1.0d,
            -0.0002013d, 0.0d, 0.9234d, 1.0d, 1.954d, 2.200032d, 3.001d, 4.9321d, 5.0d, 6.66666d, 7.396d, 8.1d,
            9.20456200d, 10.325d};
    }

    @ParameterizedTest(name = "[{index}] {0}")
    @ValueSource(strings = {
        "+", "-", "*", "/", "\\", "^", "&", "Mod"
    })
    void parseEBinaryOp(String op) {
        String opName = "EBinaryOp";
        validateExpr("\"A\" " + op + " \"B\"", "<" + opName + ">{<ELiteralValue>{\"A\"} " + op + " <ELiteralValue>{\"B\"}}");
    }

    @ParameterizedTest(name = "[{index}] {0}")
    @ValueSource(strings = {
        "<", "<=", ">", ">=", "=", "<>"
    })
    void parseECompOp(String op) {
        String opName = "ECompOp";
        validateExpr("\"A\" " + op + " \"B\"", "<" + opName + ">{<ELiteralValue>{\"A\"} " + op + " <ELiteralValue>{\"B\"}}");
    }

    @ParameterizedTest(name = "[{index}] {0}")
    @ValueSource(strings = {
        "And", "Or", "Eqv", "Xor", "Imp"
    })
    void parseELogicalOp(String op) {
        String opName = "ELogicalOp";
        validateExpr("\"A\" " + op + " \"B\"", "<" + opName + ">{<ELiteralValue>{\"A\"} " + op + " <ELiteralValue>{\"B\"}}");
    }

    @ParameterizedTest(name = "[{index}] {0}")
    @ValueSource(strings = {"True", "False", "Null"})
    void parseEConstValue(String constStr) {
        validateExpr(constStr, "<EConstValue>{" + constStr + "}");
    }

    @ParameterizedTest(name = "[{index}] {0} --> {1}")
    @CsvSource(delimiter = ';', value = {
        "\"A\"; <ELiteralValue>{\"A\"}",
        "13; <ELiteralValue>{13}",
        "-42; <EUnaryOp>{- <ELiteralValue>{42}}",
        "(+37); <EParen>{(<EUnaryOp>{+ <ELiteralValue>{37}})}"
    })
    void parseSimpleExpr1(String exprStr, String debugStr) {
        validateExpr(exprStr, debugStr);
    }

    @ParameterizedTest(name = "[{index}] {0} --> {1}")
    @CsvSource(delimiter = ';',
        quoteCharacter = '§',
        value = {
            "[Field1]; <EObjValue>{[Field1]};",
            "[Table2].[Field3]; <EObjValue>{[Table2].[Field3]};",
            "Not \"A\"; <EUnaryOp>{Not <ELiteralValue>{\"A\"}};",
            "-[Field1]; <EUnaryOp>{- <EObjValue>{[Field1]}};",
            "\"A\" Is Null; <ENullOp>{<ELiteralValue>{\"A\"} Is Null};",
            "\"A\" In (1,2,3); <EInOp>{<ELiteralValue>{\"A\"} In (<ELiteralValue>{1},<ELiteralValue>{2},<ELiteralValue>{3})};",
            "\"A\" Not Between 3 And 7; <EBetweenOp>{<ELiteralValue>{\"A\"} Not Between <ELiteralValue>{3} And <ELiteralValue>{7}};",
            "(\"A\" Or \"B\"); <EParen>{(<ELogicalOp>{<ELiteralValue>{\"A\"} Or <ELiteralValue>{\"B\"}})};",
            "IIf(\"A\",42,False); <EFunc>{IIf(<ELiteralValue>{\"A\"},<ELiteralValue>{42},<EConstValue>{False})};",
            "\"A\" Like \"a*b\"; <ELikeOp>{<ELiteralValue>{\"A\"} Like \"a*b\"(a.*b)};",
            "' \"A\" '; <ELiteralValue>{\" \"\"A\"\" \"}; \" \"\"A\"\" \"",
            "<=1 And >=0; <ELogicalOp>{<ECompOp>{<EThisValue>{<THIS_COL>} <= <ELiteralValue>{1}} And <ECompOp>{<EThisValue>{<THIS_COL>} >= <ELiteralValue>{0}}}; <= 1 And >= 0",
        })
    void parseSimpleExpr2(String exprStr, String debugStr, String cleanStr) {
        validateExpr(exprStr, debugStr, cleanStr != null ? cleanStr : exprStr);
    }

    @SuppressWarnings("checkstyle:LineLengthCheck")
    @ParameterizedTest(name = "[{index}] {0} --> {1}")
    @CsvSource(delimiter = ';', value = {
        "\"A\" Eqv \"B\"; <ELogicalOp>{<ELiteralValue>{\"A\"} Eqv <ELiteralValue>{\"B\"}}",
        "\"A\" Eqv \"B\" Xor \"C\"; <ELogicalOp>{<ELiteralValue>{\"A\"} Eqv <ELogicalOp>{<ELiteralValue>{\"B\"} Xor <ELiteralValue>{\"C\"}}}",
        "\"A\" Eqv \"B\" Xor \"C\" Or \"D\"; <ELogicalOp>{<ELiteralValue>{\"A\"} Eqv <ELogicalOp>{<ELiteralValue>{\"B\"} Xor <ELogicalOp>{<ELiteralValue>{\"C\"} Or <ELiteralValue>{\"D\"}}}}",
        "\"A\" Eqv \"B\" Xor \"C\" Or \"D\" And \"E\"; <ELogicalOp>{<ELiteralValue>{\"A\"} Eqv <ELogicalOp>{<ELiteralValue>{\"B\"} Xor <ELogicalOp>{<ELiteralValue>{\"C\"} Or <ELogicalOp>{<ELiteralValue>{\"D\"} And <ELiteralValue>{\"E\"}}}}}",
        "\"A\" Or \"B\" Or \"C\"; <ELogicalOp>{<ELogicalOp>{<ELiteralValue>{\"A\"} Or <ELiteralValue>{\"B\"}} Or <ELiteralValue>{\"C\"}}",
        "\"A\" & \"B\" Is Null; <ENullOp>{<EBinaryOp>{<ELiteralValue>{\"A\"} & <ELiteralValue>{\"B\"}} Is Null}",
        "\"A\" Or \"B\" Is Null; <ELogicalOp>{<ELiteralValue>{\"A\"} Or <ENullOp>{<ELiteralValue>{\"B\"} Is Null}}",
        "Not \"A\" & \"B\"; <EUnaryOp>{Not <EBinaryOp>{<ELiteralValue>{\"A\"} & <ELiteralValue>{\"B\"}}}",
        "Not \"A\" Or \"B\"; <ELogicalOp>{<EUnaryOp>{Not <ELiteralValue>{\"A\"}} Or <ELiteralValue>{\"B\"}}",
        "\"A\" + \"B\" Not Between 37 - 15 And 52 / 4; <EBetweenOp>{<EBinaryOp>{<ELiteralValue>{\"A\"} + <ELiteralValue>{\"B\"}} Not Between <EBinaryOp>{<ELiteralValue>{37} - <ELiteralValue>{15}} And <EBinaryOp>{<ELiteralValue>{52} / <ELiteralValue>{4}}}",
        "\"A\" + (\"B\" Not Between 37 - 15 And 52) / 4; <EBinaryOp>{<ELiteralValue>{\"A\"} + <EBinaryOp>{<EParen>{(<EBetweenOp>{<ELiteralValue>{\"B\"} Not Between <EBinaryOp>{<ELiteralValue>{37} - <ELiteralValue>{15}} And <ELiteralValue>{52}})} / <ELiteralValue>{4}}}",
    })
    void orderOfOperation(String exprStr, String debugStr) {
        validateExpr(exprStr, debugStr, exprStr);
    }

    @ParameterizedTest(name = "[{index}] {0}")
    @IntRangeSource(start = -10, end = 10, endInclusive = true)
    void simpleMathExpressions1(int i) {
        assertSoftly(softly -> {
            softly.assertThat(eval("-(" + i + ")")).isEqualTo(-i);
            softly.assertThat(eval("+(" + i + ")")).isEqualTo(i);
        });
    }

    @ParameterizedTest(name = "[{index}] {0}")
    @MethodSource("getDoublesTestData")
    void positiveDouble(double d) {
        assertThat(eval("+(" + d + ")")).isEqualTo(toBD(d));
    }

    @ParameterizedTest(name = "[{index}] {0}")
    @MethodSource("getDoublesTestData")
    void negativeDouble(double d) {
        assertThat(eval("-(" + d + ")")).isEqualTo(toBD(d).negate());
    }

    @ParameterizedTest(name = "[{index}] {0}, {1}")
    @IntMatrixSource(start = -10, end = 10, endInclusive = true)
    void simpleMathExpressions3(int i, int j) {
        assertThat(eval(i + " + " + j)).isEqualTo(i + j);
    }

    @ParameterizedTest(name = "[{index}] {0}")
    @MethodSource("getDoublesTestData")
    void simpleMathExpressions4(double d1) {
        BigDecimal bd1 = toBD(d1);
        for (double d : getDoublesTestData()) {
            BigDecimal bd2 = toBD(d);
            assertThat(eval(d1 + " + " + d)).isEqualTo(toBD(bd1.add(bd2)));
            assertThat(eval(d1 + " - " + d)).isEqualTo(toBD(bd1.subtract(bd2)));
            assertThat(eval(d1 + " * " + d)).isEqualTo(toBD(bd1.multiply(bd2)));
            if (roundToLongInt(d) == 0) {
                evalFail(d1 + " \\ " + d, ArithmeticException.class);
            } else {
                assertThat(eval(d1 + " \\ " + d)).isEqualTo(roundToLongInt(d1) / roundToLongInt(d));
            }
            if (roundToLongInt(d) == 0) {
                evalFail(d1 + " Mod " + d, ArithmeticException.class);
            } else {
                assertThat(eval(d1 + " Mod " + d)).isEqualTo(roundToLongInt(d1) % roundToLongInt(d));
            }
            if (d == 0.0d) {
                evalFail(d1 + " / " + d, ArithmeticException.class);
            } else {
                assertThat(eval(d1 + " / " + d)).isEqualTo(toBD(BuiltinOperators.divide(bd1, bd2)));
            }
        }
    }

    @ParameterizedTest(name = "[{index}] {0}, {1}")
    @IntMatrixSource(start = -10, end = 10, endInclusive = true)
    void simpleMathExpressions5(int i, int j) {
        assertThat(eval(i + " - " + j)).isEqualTo(i - j);
        assertThat(eval(i + " * " + j)).isEqualTo(i * j);
        if (j == 0L) {
            evalFail(i + " \\ " + j, ArithmeticException.class);
        } else {
            assertThat(eval(i + " \\ " + j)).isEqualTo(i / j);
        }

        if (j == 0) {
            evalFail(i + " Mod " + j, ArithmeticException.class);
        } else {
            assertThat(eval(i + " Mod " + j)).isEqualTo(i % j);
        }

        if (j == 0) {
            evalFail(i + " / " + j, ArithmeticException.class);
        } else {
            double result = (double) i / j;
            if ((int) result == result) {
                assertThat(eval(i + " / " + j)).isEqualTo((int) result);
            } else {
                assertThat(eval(i + " / " + j)).isEqualTo(result);
            }
        }

        double result = Math.pow(i, j);
        if ((int) result == result) {
            assertThat(eval(i + " ^ " + j)).isEqualTo((int) result);
        } else {
            assertThat(eval(i + " ^ " + j)).isEqualTo(result);
        }
    }

    @ParameterizedTest(name = "[{index}] {0} --> {1}")
    @CsvSource(delimiter = ';', value = {
        "-1; ='blah'<'fuzz'",
        "0; =23>56",
        "0; =23>=56",
        "-1; =13.2<=45.8",
        "0; ='blah'='fuzz'",
        "-1; ='blah'<>'fuzz'",
        "-1; =CDbl(13.2)<=CDbl(45.8)",
        "0; ='blah' Is Null",
        "-1; ='blah' Is Not Null",
        "-1; =Null Is Null",
        "0; =Null Is Not Null",
        "-1; ='blah' Between 'a' And 'z'",
        "-1; ='blah' Between 'z' And 'a'",
        "0; ='blah' Not Between 'a' And 'z'",
        "-1; ='blah' In ('foo','bar','blah')",
        "0; ='blah' Not In ('foo','bar','blah')",
        "-1; =True Xor False",
        "-1; =True Or False",
        "-1; =False Or True",
        "0; =True Imp False",
        "0; =True Eqv False",
        "-1; =Not(True Eqv False)"
    })
    void comparison(int expected, String exprStr) {
        TestContext tc = new TestContext();
        Expression expr = Expressionator.parse(Expressionator.Type.DEFAULT_VALUE, exprStr, null, tc);
        assertThat(expr.eval(tc)).isEqualTo(expected);
    }

    @ParameterizedTest(name = "[{index}] {0} --> {1}")
    @CsvSource(delimiter = ';', value = {
        "2003, 1, 2, 7, 0; =#01/02/2003# + #7:00:00 AM#",
        "2003, 1, 1, 17, 0; =#01/02/2003# - #7:00:00 AM#",
        "2003, 2, 8, 0, 0; =#01/02/2003# + '37'",
        "2003, 2, 8, 0, 0; ='37' + #01/02/2003#",
        "2003, 1, 2, 7, 0; =#01/02/2003 7:00:00 AM#"
    })
    void dateArith1(@ConvertWith(CsvToLocalDateTime.class) LocalDateTime expected, String exprStr) {
        assertThat(eval(exprStr)).isEqualTo(expected);
    }

    @ParameterizedTest(name = "[{index}] {0} --> {1}")
    @CsvSource(delimiter = ';', value = {
        "2/8/2003; =CStr(#01/02/2003# + '37')",
        "9:24:00 AM; =CStr(#7:00:00 AM# + 0.1)",
        "1/2/2003 1:10:00 PM; =CStr(#01/02/2003# + #13:10:00#)"
    })
    void dateArith2(String expected, String exprStr) {
        assertThat(eval(exprStr)).isEqualTo(expected);
    }

    @ParameterizedTest(name = "[{index}] {0}")
    @CsvSource(delimiter = ';', value = {
        "37 + Null",
        "37 - Null",
        "37 / Null",
        "37 * Null",
        "37 ^ Null",
        "37 Mod Null",
        "37 \\ Null",
        "-(Null)",
        "+(Null)",
        "Not Null",
        "Null Or 37",
        "37 And Null",
        "Null And 37",
        "37 Xor Null",
        "37 Imp Null",
        "Null Imp Null",
        "37 Eqv Null",
        "37 < Null",
        "37 > Null",
        "37 = Null",
        "37 <> Null",
        "37 <= Null",
        "37 >= Null",
        "37 Between Null And 54",
        "Null In (23, Null, 45)"
    })
    void null1(String exprStr) {
        assertThat(eval(exprStr)).isNull();
    }

    @ParameterizedTest(name = "[{index}] {0} --> {1}")
    @CsvSource(delimiter = ';', value = {
        "37; =37 & Null",
        "37; =Null & 37",
    })
    void null2(String expected, String exprStr) {
        assertThat(eval(exprStr)).isEqualTo(expected);
    }

    @ParameterizedTest(name = "[{index}] {0} --> {1}")
    @CsvSource(delimiter = ';', value = {
        "-1; =37 Or Null",
        "-1; =Null Imp 37",
        "0; =37 In (23, Null, 45)"
    })
    void null3(int expected, String exprStr) {
        assertThat(eval(exprStr)).isEqualTo(expected);
    }

    @ParameterizedTest(name = "[{index}] {0} --> {1}")
    @CsvSource(delimiter = ';', value = {
        "37; =30+7",
        "23; =30+-7",
        "23; =30-+7",
        "37; =30--7",
        "23; =30-7",

        "100; =-10^2",
        "-100; =-(10)^2",
        "-100d; =-\"10\"^2"
    })
    void trickyMathExpressions(double expected, String exprStr) {
        Object evaluated = eval(exprStr);
        assertThat(evaluated).isInstanceOf(Number.class);
        assertThat(((Number) evaluated).doubleValue()).isEqualTo(expected);
    }

    @ParameterizedTest(name = "[{index}] {0} --> {1}")
    @CsvSource(delimiter = ';', value = {
        "-98.9; =1.1+(-\"10\"^2)",
        "99; =-10E-1+10e+1",
        "-101; =-10E-1-10e+1"
    })
    void trickyMathExpressionsBd(BigDecimal expected, String exprStr) {
        assertThat(eval(exprStr)).isEqualTo(expected);
    }

    @Test
    void typeCoercion() {
        assertThat(eval("\"foo\" + \"bar\"")).isEqualTo("foobar");

        assertThat(eval("12 + \"foo\"")).isEqualTo("12foo");
        assertThat(eval("\"foo\" + 12")).isEqualTo("foo12");

        assertThat(eval("\"25\" + 12")).isEqualTo(37d);
        assertThat(eval("12 + \"25\"")).isEqualTo(37d);
        assertThat(eval("\" 25 \" + 12")).isEqualTo(37d);
        assertThat(eval("\" &h1A \" + 11")).isEqualTo(37d);
        assertThat(eval("\" &h1a \" + 11")).isEqualTo(37d);
        assertThat(eval("\" &O32 \" + 11")).isEqualTo(37d);
        assertThat(eval("\"1,025\" + 12")).isEqualTo(1037d);

        evalFail("=12 - \"foo\"", RuntimeException.class);
        evalFail("=\"foo\" - 12", RuntimeException.class);

        assertThat(eval("\"foo\" + 12 + 25")).isEqualTo("foo1225");
        assertThat(eval("12 + 25 + \"foo\"")).isEqualTo("37foo");
        assertThat(eval("\"foo\" + (12 + 25)")).isEqualTo("foo37");
        assertThat(eval("\"25foo\" + 12")).isEqualTo("25foo12");

        assertThat(eval("#1/1/2017# + 27")).isEqualTo(LocalDateTime.of(2017, 1, 28, 0, 0));
        assertThat(eval("#1/1/2017# * 3")).isEqualTo(128208);
    }

    @Test
    void likeExpression() {
        validateExpr("Like \"[abc]*\"", "<ELikeOp>{<EThisValue>{<THIS_COL>} Like \"[abc]*\"([abc].*)}", "Like \"[abc]*\"");
        assertThat(evalCondition("Like \"[abc]*\"", "afcd")).isTrue();
        assertThat(evalCondition("Like \"[abc]*\"", "fcd")).isFalse();

        validateExpr("Like  \"[abc*\"", "<ELikeOp>{<EThisValue>{<THIS_COL>} Like \"[abc*\"((?!))}", "Like \"[abc*\"");
        assertThat(evalCondition("Like \"[abc*\"", "afcd")).isFalse();
        assertThat(evalCondition("Like \"[abc*\"", "fcd")).isFalse();
        assertThat(evalCondition("Not Like \"[abc*\"", "fcd")).isTrue();
        assertThat(evalCondition("Like \"[abc*\"", "")).isFalse();
    }

    @Test
    void literalDefaultValue() {
        assertThat(eval("=CDbl(9)-37 & \" blah \"", Value.Type.STRING)).isEqualTo("-28 blah ");
        assertThat(eval("CDbl(9)-37 & \" blah \"", Value.Type.STRING)).isEqualTo("CDbl(9)-37 & \" blah \"");

        assertThat(eval("CDbl(9)-37", Value.Type.DOUBLE)).isEqualTo(-28d);
        assertThat(eval("CDbl(9)-37", Value.Type.DOUBLE)).isEqualTo(-28d);
    }

    @ParameterizedTest(name = "[{index}] {0}, {1}, \"{2}\"")
    @CsvSource(delimiter = ';', nullValues = {"null"}, quoteCharacter = '§', value = {
        "DEFAULT_VALUE; SHORT_DATE_TIME; Now()",
        "DEFAULT_VALUE; NUMERIC; 0",
        "FIELD_VALIDATOR; DOUBLE; <=1 And >=0",
        "FIELD_VALIDATOR; SHORT_DATE_TIME; >=#1/1/1900#",
        "DEFAULT_VALUE; BOOLEAN; No",
        "DEFAULT_VALUE; SHORT_DATE_TIME; Null",
        "DEFAULT_VALUE; TEXT; NEW",
        "DEFAULT_VALUE; LONG; 0.0",
        "DEFAULT_VALUE; LONG; 1",
        "DEFAULT_VALUE; DOUBLE; 1.0",
        "DEFAULT_VALUE; LONG; 3",
        "DEFAULT_VALUE; LONG; -1",
        "DEFAULT_VALUE; GUID; GenGUID()",
        "FIELD_VALIDATOR; TEXT; Like \"http://*\"",
        "DEFAULT_VALUE; BOOLEAN; True",
        "DEFAULT_VALUE; SHORT_DATE_TIME; Date()",
        "DEFAULT_VALUE; TEXT; \"\"",
        "DEFAULT_VALUE; BOOLEAN; False",
        "DEFAULT_VALUE; LONG; 524287",
        "DEFAULT_VALUE; LONG; 5",
        "DEFAULT_VALUE; LONG; 10",
        "DEFAULT_VALUE; TEXT; '        '",
        "EXPRESSION; MONEY; [UnitPrice]*[Quantity]",
        "DEFAULT_VALUE; TEXT; \"UTC\"",
        "EXPRESSION; BIG_INT; [BigNum]+10",
        "EXPRESSION; TEXT; IIf(IsNull([LastName]),IIf(IsNull([FirstName]),[Company],[FirstName]),IIf(IsNull([FirstName]),[LastName],[FirstName] & \" \" & [LastName]))",
        "EXPRESSION; TEXT; IIf(IsNull([LastName]),IIf(IsNull([FirstName]),[Company],[FirstName]),IIf(IsNull([FirstName]),[LastName],[LastName] & \", \" & [FirstName]))",
        "RECORD_VALIDATOR; null; Not IsNull([Email] & [FullName] & [Login])",
        "DEFAULT_VALUE; DOUBLE; =0",
        "EXPRESSION; DOUBLE; [InitialLevel]+[Received]-[Shipped]-[Waste]",
        "EXPRESSION; DOUBLE; [OnHand]-[Allocated]",
        "EXPRESSION; DOUBLE; [Available]+[OnOrder]-[BackOrdered]",
        "EXPRESSION; DOUBLE; IIf([TargetLevel]-[CurrentLevel]>0,[TargetLevel]-[CurrentLevel],0)",
        "EXPRESSION; DOUBLE; IIf([BelowTargetLevel]>0,IIf([BelowTargetLevel]<[MinimumReorderQuantity],[MinimumReorderQuantity],[BelowTargetLevel]),0)",
        "EXPRESSION; MONEY; [SubTotal]+[Tax]+[Shipping]",
        "EXPRESSION; MONEY; [UnitPrice]*[Quantity]*(1-[Discount])",
        "DEFAULT_VALUE; TEXT; =\"None\"",
        "EXPRESSION; BOOLEAN; ([StatusID]=10)",
        "EXPRESSION; BOOLEAN; ([StatusID]>=30)",
        "EXPRESSION; BOOLEAN; [StatusID]>=40",
        "EXPRESSION; BOOLEAN; [StatusID]>50",
        "EXPRESSION; BOOLEAN; ([StatusID]=20)",
        "DEFAULT_VALUE; SHORT_DATE_TIME; =Date()",
        "EXPRESSION; DOUBLE; Month([OrderDate])",
        "EXPRESSION; DOUBLE; Year([OrderDate])",
        "EXPRESSION; MONEY; [OrderSubTotal]+[Tax]+[ShippingFee]",
        "EXPRESSION; DOUBLE; IIf([OrderMonth]<=3,1,IIf([OrderMonth]<=6,2,IIf([OrderMonth]<=9,3,4)))",
        "EXPRESSION; BOOLEAN; ([StatusID]=0)",
        "EXPRESSION; BOOLEAN; ([StatusID]=30) And (Not IsNull([ClosedDate]))",
        "EXPRESSION; BOOLEAN; ([StatusID]>=20) And (Not IsNull([ShippedDate]))",
        "EXPRESSION; BOOLEAN; ([StatusID]>=10)",
        "EXPRESSION; BOOLEAN; Not [IsCompleted]",
        "EXPRESSION; DOUBLE; [Quantity]*[UnitCost]",
        "DEFAULT_VALUE; BOOLEAN; =False",
        "EXPRESSION; MONEY; [OrderSubTotal]+[ShippingFee]+[Taxes]",
        "EXPRESSION; BOOLEAN; Not IsNull([ClosedDate])",
        "EXPRESSION; BOOLEAN; Not IsNull([SubmittedDate])",
        "EXPRESSION; BOOLEAN; Not [IsSubmitted]",
        "DEFAULT_VALUE; SHORT_DATE_TIME; =Now()",
        "DEFAULT_VALUE; LONG; =Int(13)",
        "FIELD_VALIDATOR; SHORT_DATE_TIME; <Date()",
        "FIELD_VALIDATOR; MONEY; >=0",
        "FIELD_VALIDATOR; INT; >0",
        "FIELD_VALIDATOR; FLOAT; Between 0 And 1",
        "DEFAULT_VALUE; BOOLEAN; =No",
        "EXPRESSION; TEXT; [LastName] & \", \" & [FirstName]",
        "EXPRESSION; LONG; Len([LastFirst])",
        "EXPRESSION; MONEY; [Salary]/12",
        "EXPRESSION; BOOLEAN; [Salary]>100000",
        "EXPRESSION; MEMO; [LastName] & \", \" & [FirstName] & \"=\" & [LastFirst]",
        "EXPRESSION; NUMERIC; [Salary]/52",
        "EXPRESSION; MONEY; [Salary]",
        "EXPRESSION; BOOLEAN; True",
        "EXPRESSION; NUMERIC; [Popularity]",
        "EXPRESSION; FLOAT; [Salary]*0.13/[DecimalTest]",
        "EXPRESSION; NUMERIC; ([Salary] * [MonthlySalary] / [DecimalTest]) * 34.12342134",
        "DEFAULT_VALUE; COMPLEX_TYPE; \"data4\"",
        "EXPRESSION; DOUBLE; NPer(1,2,3,4,5)",
        "EXPRESSION; DOUBLE; [Time Field]",
        "DEFAULT_VALUE; TEXT; =Rnd(25)",
        "DEFAULT_VALUE; TEXT; =Rnd(13)",
        "DEFAULT_VALUE; TEXT; =Rnd(-1)",
        "DEFAULT_VALUE; TEXT; =Rnd(-2)",
        "DEFAULT_VALUE; TEXT; =Rnd()",
        "RECORD_VALIDATOR; null; [Field4]>10",
        "EXPRESSION; DOUBLE; [Field6]+3",
        "EXPRESSION; DOUBLE; [Table4].[Field1]+4",
        "EXPRESSION; LONG; [Field5]+5",
        "DEFAULT_VALUE; LONG; 134217727",
        "DEFAULT_VALUE; TEXT; '+P-E'",
        "FIELD_VALIDATOR; TEXT; Is Not Null"
    })
    void parseSomeExprs(Expressionator.Type type, DataType dType, String exprStr) {
        TestContext tc = new TestContext() {
            @Override
            public Value getThisColumnValue() {
                return ValueSupport.toValue(23.0);
            }

            @Override
            public Value getIdentifierValue(Identifier identifier) {
                return ValueSupport.toValue(23.0);
            }
        };

        Value.Type resultType = Optional.ofNullable(dType).map(BaseEvalContext::toValueType).orElse(null);

        Expression expr = Expressionator.parse(type, exprStr, resultType, tc);
        assertThat(expr).isNotNull();

        assertThatCode(() -> expr.eval(tc)).doesNotThrowAnyException();
    }

    @ParameterizedTest(name = "[{index}] {0} --> {1}")
    @CsvSource(delimiter = ';', value = {
        "''; empty",
        "=; found?",
        "=(34 + 5; closing",
        "=(34 + ); found?",
        "=(34 + [A].[B].[C].[D]); object reference",
        "=34 + 5,; delimiter",
        "=Foo(); find function",
        "=(/37); left expression",
        "=(>37); left expression",
        "=(And 37); left expression",
        "=37 In 42; 'In' expression",
        "=37 Between 42; 'Between' expression",
        "=(3 + 5) Rnd(); multiple expressions"
    })
    void invalidExpression(String exprStr, String msgStr) {
        ParseException ex = catchThrowableOfType(ParseException.class, () -> eval(exprStr));
        assertThat(ex.getMessage()).contains(msgStr);
    }

    private static void validateExpr(String exprStr, String debugStr) {
        validateExpr(exprStr, debugStr, exprStr);
    }

    private static void validateExpr(String exprStr, String debugStr, String cleanStr) {
        TestContext tc = new TestContext();
        Expression expr = Expressionator.parse(Expressionator.Type.FIELD_VALIDATOR, exprStr, null, tc);
        String foundDebugStr = expr.toDebugString(tc);
        if (foundDebugStr.startsWith("<EImplicitCompOp>")) {
            assertThat(foundDebugStr).isEqualTo("<EImplicitCompOp>{<EThisValue>{<THIS_COL>} = " + debugStr + "}");
        } else {
            assertThat(foundDebugStr).isEqualTo(debugStr);
        }
        assertThat(expr.toCleanString(tc)).isEqualTo(cleanStr);
        assertThat(expr.toRawString()).isEqualTo(exprStr);
    }

    static Object eval(String exprStr) {
        return eval(exprStr, (Value.Type) null);
    }

    static Object eval(String exprStr, Locale locale) {
        TestContext tc = new TestContext(locale);
        Expression expr = Expressionator.parse(Expressionator.Type.DEFAULT_VALUE, exprStr, null, tc);
        return expr.eval(tc);
    }

    static Object eval(String exprStr, Value.Type resultType) {
        TestContext tc = new TestContext();
        Expression expr = Expressionator.parse(Expressionator.Type.DEFAULT_VALUE, exprStr, resultType, tc);
        return expr.eval(tc);
    }

    private static void evalFail(String exprStr, Class<? extends Exception> failure) {
        TestContext tc = new TestContext();
        Expression expr = Expressionator.parse(Expressionator.Type.DEFAULT_VALUE, exprStr, null, tc);
        assertThatThrownBy(() -> expr.eval(tc)).isInstanceOf(failure);
    }

    private static Boolean evalCondition(String exprStr, String thisVal) {
        TestContext tc = new TestContext(ValueSupport.toValue(thisVal));
        Expression expr = Expressionator.parse(Expressionator.Type.FIELD_VALIDATOR, exprStr, null, tc);
        return (Boolean) expr.eval(tc);
    }

    static int roundToLongInt(double d) {
        return BigDecimal.valueOf(d).setScale(0, NumberFormatter.ROUND_MODE).intValueExact();
    }

    static BigDecimal toBD(double d) {
        return toBD(BigDecimal.valueOf(d));
    }

    static BigDecimal toBD(BigDecimal bd) {
        return ValueSupport.normalize(bd);
    }

    static class TestContext implements Expressionator.ParseContext, EvalContext {
        private final Value               thisVal;
        private final Locale              locale;
        private final RandomContext       rndCtx   = new RandomContext();
        private final Map<String, Object> bindings = new HashMap<>();

        TestContext() {
            this((Value) null);
        }

        TestContext(Value thisVal) {
            this.thisVal = thisVal;
            locale = Locale.US;
        }

        TestContext(Locale locale) {
            thisVal = null;
            this.locale = locale;
        }

        @Override
        public Locale getLocale() {
            return locale;
        }

        @Override
        public Value.Type getResultType() {
            return null;
        }

        @Override
        public TemporalConfig getTemporalConfig() {
            return TemporalConfig.US_TEMPORAL_CONFIG;
        }

        @Override
        public DateTimeFormatter createDateFormatter(String formatStr) {
            return DateTimeFormatter.ofPattern(formatStr, TemporalConfig.US_TEMPORAL_CONFIG.getLocale());
        }

        @Override
        public ZoneId getZoneId() {
            return TEST_TZ.toZoneId();
        }

        @Override
        public NumericConfig getNumericConfig() {
            return NumericConfig.US_NUMERIC_CONFIG;
        }

        @Override
        public DecimalFormat createDecimalFormat(String formatStr) {
            return new DecimalFormat(formatStr, NumericConfig.US_NUMERIC_CONFIG.getDecimalFormatSymbols());
        }

        @Override
        public FunctionLookup getFunctionLookup() {
            return DefaultFunctions.LOOKUP;
        }

        @Override
        public Value getThisColumnValue() {
            if (thisVal == null) {
                throw new UnsupportedOperationException();
            }
            return thisVal;
        }

        @Override
        public Value getIdentifierValue(Identifier identifier) {
            throw new UnsupportedOperationException();
        }

        @Override
        public float getRandom(Integer seed) {
            return rndCtx.getRandom(seed);
        }

        @Override
        public Map<String, Object> getBindings() {
            return bindings;
        }

        @Override
        public Object get(String key) {
            return bindings.get(key);
        }

        @Override
        public void put(String key, Object value) {
            bindings.put(key, value);
        }
    }

}
