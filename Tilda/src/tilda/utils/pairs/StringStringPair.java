/* ===========================================================================
 * Copyright (C) 2015 CapsicoHealth Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package tilda.utils.pairs;

import java.util.List;

/**
 * @author ldh
 *
 */
public class StringStringPair
  {
    public StringStringPair(String N, String V)
      {
        _N = N;
        _V = V;
      }

    public final String _N;
    public final String _V;
    public static String print(List<StringStringPair> _Errors, String separator)
      {
        StringBuilder str = new StringBuilder();
        for (StringStringPair P : _Errors)
          {
            str.append(P._N).append("=").append(P._V).append(separator);
          }
        return str.toString();
      }

  }
